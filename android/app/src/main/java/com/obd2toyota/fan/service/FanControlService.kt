package com.obd2toyota.fan.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.obd2toyota.fan.MainActivity
import com.obd2toyota.fan.obd.ConnectionState
import com.obd2toyota.fan.obd.ElmBluetoothClient
import com.obd2toyota.fan.obd.FanMode
import com.obd2toyota.fan.obd.TelemetryState
import com.obd2toyota.fan.obd.ToyotaFanProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FanControlService : Service() {

    companion object {
        const val CHANNEL_ID = "auris_fan_obd2_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_CONNECT = "com.obd2toyota.fan.CONNECT"
        const val ACTION_DISCONNECT = "com.obd2toyota.fan.DISCONNECT"
        const val ACTION_SET_MODE = "com.obd2toyota.fan.SET_MODE"
        const val ACTION_SET_THRESHOLD = "com.obd2toyota.fan.SET_THRESHOLD"
        const val ACTION_STOP_COOLING = "com.obd2toyota.fan.STOP_COOLING"
        const val ACTION_TEST_FAN = "com.obd2toyota.fan.TEST_FAN"
        const val ACTION_EXIT = "com.obd2toyota.fan.EXIT"

        const val EXTRA_DEVICE_ADDRESS = "device_address"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val EXTRA_FAN_MODE = "fan_mode"
        const val EXTRA_THRESHOLD_C = "threshold_c"

        private val _state = MutableStateFlow(TelemetryState())
        val state: StateFlow<TelemetryState> = _state.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = ElmBluetoothClient()
    private var workerJob: Job? = null
    private var testRequested: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var desiredAddress: String? = null
    private var desiredName: String = "OBD II"
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val addr = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                val name = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: "OBD II"
                if (!addr.isNullOrBlank()) {
                    desiredAddress = addr
                    desiredName = name
                    _state.update {
                        it.copy(
                            deviceAddress = addr,
                            deviceName = name,
                            connectionState = ConnectionState.CONNECTING,
                            statusText = "Підключення до $name..."
                        )
                    }
                    startForeground(NOTIFICATION_ID, buildNotification())
                    acquireWakeLock()
                    startLoop()
                }
            }

            ACTION_SET_MODE -> {
                val modeName = intent.getStringExtra(EXTRA_FAN_MODE)
                val mode = runCatching { FanMode.valueOf(modeName ?: "") }.getOrNull() ?: FanMode.AUTO
                val earlyEnabled = mode == FanMode.EARLY_AUTO
                _state.update {
                    it.copy(
                        fanMode = mode,
                        earlyCoolingEnabled = earlyEnabled,
                        activeFanSpeed = mode.speedLevel ?: it.activeFanSpeed
                    )
                }
                addLog("Режим -> ${mode.label}")
                updateNotification()
            }

            ACTION_SET_THRESHOLD -> {
                val temp = intent.getIntExtra(EXTRA_THRESHOLD_C, 30).coerceIn(25, 45)
                _state.update { it.copy(earlyTempThresholdC = temp) }
                addLog("Поріг раннього охолодження -> ${temp}°C")
                updateNotification()
            }

            ACTION_STOP_COOLING -> {
                _state.update {
                    it.copy(
                        fanMode = FanMode.AUTO,
                        earlyCoolingEnabled = false,
                        activeFanSpeed = 0
                    )
                }
                addLog("Повернення вентилятора в AUTO")
                updateNotification()
            }

            ACTION_TEST_FAN -> {
                testRequested = true
                addLog("Заплановано тест команд вентилятора...")
            }

            ACTION_DISCONNECT, ACTION_EXIT -> {
                disconnectAndStop()
            }
        }
        return if (intent?.action == ACTION_EXIT || intent?.action == ACTION_DISCONNECT) {
            START_NOT_STICKY
        } else {
            START_STICKY
        }
    }

    private fun startLoop() {
        workerJob?.cancel()
        workerJob = scope.launch {
            var retryDelayMs = 2000L
            var loopCounter = 0
            while (isActive) {
                val address = desiredAddress ?: break
                if (!client.isConnected) {
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.CONNECTING,
                            statusText = "Підключення до $desiredName..."
                        )
                    }
                    updateNotification()

                    val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                    val btAdapter = btManager.adapter
                    if (btAdapter == null || !btAdapter.isEnabled) {
                        _state.update {
                            it.copy(
                                connectionState = ConnectionState.ERROR,
                                statusText = "Bluetooth вимкнено"
                            )
                        }
                        addLog("Bluetooth вимкнено — чекаю 3с")
                        updateNotification()
                        delay(3000)
                        continue
                    }

                    try {
                        val initLogs = client.connect(address, btAdapter)
                        initLogs.forEach { addLog(it) }
                        retryDelayMs = 2000L
                        _state.update {
                            it.copy(
                                connectionState = ConnectionState.CONNECTED,
                                statusText = "Підключено до $desiredName"
                            )
                        }
                        updateNotification()
                    } catch (e: Exception) {
                        _state.update {
                            it.copy(
                                connectionState = ConnectionState.ERROR,
                                statusText = "Немає зв’язку (повтор...)"
                            )
                        }
                        addLog("Помилка підключення: ${e.message}")
                        updateNotification()
                        delay(retryDelayMs)
                        retryDelayMs = (retryDelayMs * 1.5).toLong().coerceAtMost(10000L)
                        continue
                    }
                }

                // Connected: run 1-tap fan command test if requested, otherwise poll & keep-alive
                try {
                    if (testRequested) {
                        testRequested = false
                        addLog("--- ТЕСТ КОМАНД ВЕНТИЛЯТОРА ---")
                        for ((label, sequence) in ToyotaFanProtocol.FAN_DIAG_PROBES) {
                            val parts = sequence.split("|")
                            var last = ""
                            for (cmd in parts) {
                                last = client.sendCommand(cmd, timeoutMs = 2200)
                                delay(120)
                            }
                            addLog("$label -> ${last.ifBlank { "(порожньо)" }}")
                        }
                        addLog("--- ТЕСТ ЗАВЕРШЕНО ---")
                    }

                    // Prioritize fast fan keep-alive so the Toyota HV ECU never times out (~3-4s) and turns the fan off!
                    val cur = _state.value
                    var volt = cur.voltageV
                    var tempC = cur.batteryTempC

                    val needTelemetryPoll = (cur.fanMode == FanMode.AUTO ||
                        cur.fanMode == FanMode.EARLY_AUTO ||
                        loopCounter % 8 == 0)

                    if (needTelemetryPoll) {
                        // 1. Voltage
                        val voltRaw = client.sendCommand(ToyotaFanProtocol.VOLTAGE_COMMAND, timeoutMs = 800)
                        volt = ToyotaFanProtocol.parseVoltage(voltRaw) ?: volt
                        delay(60)

                        // 2. Battery temperature (exact Gen 3 / Auris 2187 formula)
                        val tempRaw = client.sendCommand(ToyotaFanProtocol.BATTERY_TEMP_COMMAND, timeoutMs = 1500)
                        val detailed = ToyotaFanProtocol.parseBatteryTempsDetailed(tempRaw)
                        if (detailed != null) {
                            tempC = detailed.maxPackTempC ?: tempC
                            if (loopCounter % 16 == 0) {
                                addLog(
                                    "ВВБ TB1=${detailed.tb1C?.let { "%.1f".format(it) } ?: "—"} " +
                                        "TB2=${detailed.tb2C?.let { "%.1f".format(it) } ?: "—"} " +
                                        "TB3=${detailed.tb3C?.let { "%.1f".format(it) } ?: "—"} " +
                                        "(впуск=${detailed.intakeC?.let { "%.1f".format(it) } ?: "—"}) °C"
                                )
                            }
                        }
                        delay(60)
                    }
                    loopCounter++

                    // 3. Determine effective speed
                    val targetSpeed = when (cur.fanMode) {
                        FanMode.AUTO -> 0
                        FanMode.MAX -> 6
                        FanMode.EARLY_AUTO -> {
                            when {
                                tempC == null -> cur.activeFanSpeed
                                tempC >= cur.earlyTempThresholdC + 4 -> 6
                                tempC >= cur.earlyTempThresholdC -> 4
                                tempC <= cur.earlyTempThresholdC - 2 -> 0
                                else -> cur.activeFanSpeed
                            }
                        }
                        else -> cur.fanMode.speedLevel ?: 0
                    }

                    // 4. Send fan speed keep-alive command with fast single-frame exit ("1")
                    var lastReply = cur.lastEcuReply
                    if (targetSpeed > 0 || cur.activeFanSpeed != 0) {
                        val fanCmd = ToyotaFanProtocol.fanSpeedCommand(targetSpeed)
                        val fanRaw = client.sendCommand(fanCmd, timeoutMs = 1100)
                        val ack = ToyotaFanProtocol.isFanAck(fanRaw)
                        lastReply = if (ack) {
                            "$fanCmd -> OK (70 81)"
                        } else {
                            "$fanCmd -> ${fanRaw.ifBlank { "(немає відповіді)" }}"
                        }
                        // Log state changes, errors, or every 5th OK keep-alive so the log stays clean
                        if (targetSpeed != cur.activeFanSpeed || !ack || loopCounter % 5 == 0) {
                            addLog(lastReply)
                        }
                        // If ELM327 printed STOPPED or dropped header, re-lock 7E2/7EA immediately
                        if (!ack && fanRaw.contains("STOPPED", ignoreCase = true)) {
                            delay(60)
                            client.sendCommand("ATSH ${ToyotaFanProtocol.HV_ECU_REQUEST_HEADER}", timeoutMs = 600)
                            client.sendCommand("ATCRA ${ToyotaFanProtocol.HV_ECU_RESPONSE_FILTER}", timeoutMs = 600)
                        }
                    }

                    _state.update {
                        it.copy(
                            voltageV = volt,
                            batteryTempC = tempC,
                            activeFanSpeed = targetSpeed,
                            lastEcuReply = lastReply,
                            connectionState = ConnectionState.CONNECTED,
                            statusText = if (targetSpeed > 0) {
                                "Підключено • Вентилятор $targetSpeed/6"
                            } else {
                                "Підключено до $desiredName"
                            }
                        )
                    }
                    updateNotification()

                    // Keep-alive interval: 1.0s when fan is forced (prevents ECU timeout), 2.5s in AUTO
                    delay(if (targetSpeed > 0) 1000L else 2500L)
                } catch (e: Exception) {
                    addLog("Втрата зв’язку: ${e.message}")
                    client.close()
                    _state.update {
                        it.copy(
                            connectionState = ConnectionState.ERROR,
                            statusText = "Перепідключення..."
                        )
                    }
                    updateNotification()
                    delay(1500)
                }
            }
        }
    }

    private fun disconnectAndStop() {
        workerJob?.cancel()
        workerJob = null
        scope.launch {
            try {
                if (client.isConnected) {
                    client.sendCommand(ToyotaFanProtocol.fanSpeedCommand(0), timeoutMs = 1000)
                }
            } catch (_: Exception) {
            }
            client.close()
        }
        desiredAddress = null
        releaseWakeLock()
        _state.update {
            it.copy(
                connectionState = ConnectionState.DISCONNECTED,
                statusText = "Відключено",
                activeFanSpeed = 0
            )
        }
        addLog("Відключено")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun addLog(message: String) {
        val line = "[${timeFmt.format(Date())}] $message"
        _state.update { it.copy(logs = (listOf(line) + it.logs).take(60)) }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OBD2ToyotaFan::KeepAlive")
        wakeLock?.acquire(4 * 60 * 60 * 1000L) // up to 4 hours driving session
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Охолодження ВВБ OBD2",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Підтримка зв’язку з OBD2 і керування вентилятором у фоні"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val s = _state.value
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopCoolingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FanControlService::class.java).setAction(ACTION_STOP_COOLING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FanControlService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val tempText = s.batteryTempC?.let { "%.1f°C".format(it) } ?: "—"
        val fanText = if (s.activeFanSpeed > 0) "Швидкість ${s.activeFanSpeed}/6" else "AUTO"
        val title = "Auris Fan OBD2 • $fanText"
        val content = "${s.statusText} • ВВБ: $tempText"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "AUTO", stopCoolingIntent)
            .addAction(0, "Вимкнути", disconnectIntent)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        workerJob?.cancel()
        client.close()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
