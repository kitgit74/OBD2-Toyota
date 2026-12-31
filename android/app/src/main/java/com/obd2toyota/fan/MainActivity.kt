package com.obd2toyota.fan

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ExitToApp
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.obd2toyota.fan.obd.ConnectionState
import com.obd2toyota.fan.obd.FanMode
import com.obd2toyota.fan.service.FanControlService
import com.obd2toyota.fan.updater.AppUpdater
import com.obd2toyota.fan.updater.ReleaseInfo
import com.obd2toyota.fan.updater.UpdateCheckResult
import kotlinx.coroutines.launch

data class PairedBtDevice(val name: String, val address: String)

private val BgDark = Color(0xFF0D1117)
private val CardDark = Color(0xFF161B22)
private val CardBorder = Color(0xFF28303D)
private val AccentCyan = Color(0xFF00D4FF)
private val AccentGreen = Color(0xFF10B981)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)
private val TextMuted = Color(0xFF8B949E)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgDark,
                    surface = CardDark,
                    primary = AccentCyan
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = BgDark) {
                    FanControlScreen()
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
private fun loadPairedDevices(context: Context): List<PairedBtDevice> {
    val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    val adapter = btManager.adapter ?: return emptyList()
    return runCatching {
        adapter.bondedDevices.map {
            PairedBtDevice(name = it.name ?: "Невідомий", address = it.address)
        }.sortedByDescending {
            it.name.contains("OBD", ignoreCase = true) ||
                it.name.contains("ELM", ignoreCase = true) ||
                it.name.contains("vLinker", ignoreCase = true)
        }
    }.getOrDefault(emptyList())
}

@Composable
fun FanControlScreen() {
    val context = LocalContext.current
    val state by FanControlService.state.collectAsState()

    var hasPermissions by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        hasPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            grants[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else {
            true
        }
    }

    LaunchedEffect(Unit) {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty() && !hasPermissions) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    val pairedDevices = remember(hasPermissions) {
        if (hasPermissions) loadPairedDevices(context) else emptyList()
    }
    var selectedDevice by remember(pairedDevices) {
        mutableStateOf(pairedDevices.firstOrNull())
    }
    var dropdownOpen by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    var updateStatus by remember { mutableStateOf("Версія v${BuildConfig.VERSION_NAME}") }
    var availableRelease by remember { mutableStateOf<ReleaseInfo?>(null) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var isDownloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    var showTokenInput by remember { mutableStateOf(false) }
    var githubToken by remember { mutableStateOf(AppUpdater.getSavedToken(context)) }

    val statusColor by animateColorAsState(
        targetValue = when (state.connectionState) {
            ConnectionState.CONNECTED -> AccentGreen
            ConnectionState.CONNECTING -> AccentAmber
            ConnectionState.ERROR -> AccentRed
            ConnectionState.DISCONNECTED -> TextMuted
        },
        label = "statusColor"
    )

    val isMaxActive = state.fanMode == FanMode.MAX
    val bigButtonColor by animateColorAsState(
        targetValue = if (isMaxActive) AccentCyan else Color(0xFF1F2937),
        label = "bigBtnColor"
    )
    val bigButtonTextColor by animateColorAsState(
        targetValue = if (isMaxActive) Color(0xFF04131A) else Color.White,
        label = "bigBtnTextColor"
    )

    fun sendServiceAction(action: String, block: Intent.() -> Unit = {}) {
        val intent = Intent(context, FanControlService::class.java).apply {
            this.action = action
            block()
        }
        if (action == FanControlService.ACTION_CONNECT) {
            ContextCompat.startForegroundService(context, intent)
        } else {
            context.startService(intent)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Auris Hybrid Fan",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "Toyota Auris 1.8 Hybrid (2015) • v${BuildConfig.VERSION_NAME}",
                    fontSize = 12.sp,
                    color = TextMuted
                )
            }
            OutlinedButton(
                onClick = {
                    val exitIntent = Intent(context, FanControlService::class.java)
                        .setAction(FanControlService.ACTION_EXIT)
                    context.startService(exitIntent)
                    (context as? Activity)?.finishAffinity()
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentRed)
            ) {
                Icon(
                    imageVector = Icons.Rounded.ExitToApp,
                    contentDescription = "Вийти",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(text = "Вийти", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Spacer(Modifier.height(20.dp))

        // Connection status + device picker card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(CardDark)
                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = state.statusText,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                }
                Icon(
                    imageVector = if (state.connectionState == ConnectionState.CONNECTED) {
                        Icons.Rounded.BluetoothConnected
                    } else {
                        Icons.Rounded.Bluetooth
                    },
                    contentDescription = null,
                    tint = statusColor
                )
            }

            Spacer(Modifier.height(12.dp))

            // Device dropdown
            Box(modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        if (!hasPermissions && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            permissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                        } else {
                            dropdownOpen = true
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = selectedDevice?.let { "${it.name} (${it.address})" }
                            ?: if (hasPermissions) "Обери OBD2 пристрій" else "Надай дозвіл Bluetooth",
                        color = Color.White,
                        maxLines = 1
                    )
                }
                DropdownMenu(
                    expanded = dropdownOpen,
                    onDismissRequest = { dropdownOpen = false }
                ) {
                    if (pairedDevices.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text("Немає спарених Bluetooth-пристроїв") },
                            onClick = { dropdownOpen = false }
                        )
                    } else {
                        pairedDevices.forEach { dev ->
                            DropdownMenuItem(
                                text = { Text("${dev.name}  •  ${dev.address}") },
                                onClick = {
                                    selectedDevice = dev
                                    dropdownOpen = false
                                }
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            val isActive = state.connectionState == ConnectionState.CONNECTED ||
                state.connectionState == ConnectionState.CONNECTING

            Button(
                onClick = {
                    if (isActive) {
                        sendServiceAction(FanControlService.ACTION_DISCONNECT)
                    } else {
                        val dev = selectedDevice
                        if (dev != null) {
                            sendServiceAction(FanControlService.ACTION_CONNECT) {
                                putExtra(FanControlService.EXTRA_DEVICE_ADDRESS, dev.address)
                                putExtra(FanControlService.EXTRA_DEVICE_NAME, dev.name)
                            }
                        }
                    }
                },
                enabled = isActive || selectedDevice != null,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isActive) AccentRed else AccentGreen,
                    contentColor = Color.White
                )
            ) {
                Text(
                    text = if (isActive) "Відключити" else "Підключити OBD2",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }
        }

        Spacer(Modifier.height(22.dp))

        // Big color-changing MAX COOLING button
        Box(
            modifier = Modifier
                .size(210.dp)
                .clip(CircleShape)
                .background(bigButtonColor)
                .border(
                    width = 4.dp,
                    color = if (isMaxActive) Color(0xFF99F0FF) else CardBorder,
                    shape = CircleShape
                )
                .clickable {
                    val nextMode = if (isMaxActive) FanMode.AUTO else FanMode.MAX
                    sendServiceAction(FanControlService.ACTION_SET_MODE) {
                        putExtra(FanControlService.EXTRA_FAN_MODE, nextMode.name)
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Rounded.Air,
                    contentDescription = "Fan",
                    tint = bigButtonTextColor,
                    modifier = Modifier.size(56.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (isMaxActive) "MAX ON" else "MAX",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = bigButtonTextColor
                )
                Text(
                    text = if (isMaxActive) "Натисни для AUTO" else "Охолодження 6/6",
                    fontSize = 12.sp,
                    color = bigButtonTextColor.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center
                )
            }
        }

        Spacer(Modifier.height(22.dp))

        // Live telemetry cards
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MetricCard(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Thermostat,
                label = "Батарея ВВБ",
                value = state.batteryTempC?.let { "%.1f °C".format(it) } ?: "— °C",
                accent = when {
                    (state.batteryTempC ?: 0f) >= 40f -> AccentRed
                    (state.batteryTempC ?: 0f) >= 33f -> AccentAmber
                    else -> AccentCyan
                }
            )
            MetricCard(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Bolt,
                label = "Напруга",
                value = state.voltageV?.let { "%.1f V".format(it) } ?: "— V",
                accent = AccentGreen
            )
        }

        Spacer(Modifier.height(16.dp))

        // Speed selector pills (AUTO, 1..6)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(CardDark)
                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                .padding(16.dp)
        ) {
            Text(
                text = "Швидкість вентилятора",
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                fontSize = 14.sp
            )
            Spacer(Modifier.height(10.dp))
            val quickModes = listOf(
                FanMode.AUTO,
                FanMode.MANUAL_1,
                FanMode.MANUAL_2,
                FanMode.MANUAL_3,
                FanMode.MANUAL_4,
                FanMode.MANUAL_5,
                FanMode.MAX
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                quickModes.forEach { mode ->
                    val selected = state.fanMode == mode
                    Box(
                        modifier = Modifier
                            .weight(if (mode == FanMode.AUTO || mode == FanMode.MAX) 1.5f else 1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) AccentCyan else Color(0xFF212834))
                            .clickable {
                                sendServiceAction(FanControlService.ACTION_SET_MODE) {
                                    putExtra(FanControlService.EXTRA_FAN_MODE, mode.name)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (mode == FanMode.MAX) "MAX" else mode.label,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) Color(0xFF04131A) else Color.White
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Early Auto Cooling card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(CardDark)
                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Вмикати раніше (AUTO+)",
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        fontSize = 15.sp
                    )
                    Text(
                        text = "При ${state.earlyTempThresholdC}°C → 4/6, при ${state.earlyTempThresholdC + 4}°C → MAX",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = state.fanMode == FanMode.EARLY_AUTO,
                    onCheckedChange = { checked ->
                        val next = if (checked) FanMode.EARLY_AUTO else FanMode.AUTO
                        sendServiceAction(FanControlService.ACTION_SET_MODE) {
                            putExtra(FanControlService.EXTRA_FAN_MODE, next.name)
                        }
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = AccentCyan)
                )
            }
            Slider(
                value = state.earlyTempThresholdC.toFloat(),
                onValueChange = { value ->
                    sendServiceAction(FanControlService.ACTION_SET_THRESHOLD) {
                        putExtra(FanControlService.EXTRA_THRESHOLD_C, value.toInt())
                    }
                },
                valueRange = 25f..45f,
                steps = 19,
                colors = SliderDefaults.colors(
                    thumbColor = AccentCyan,
                    activeTrackColor = AccentCyan
                )
            )
        }

        Spacer(Modifier.height(16.dp))

        // In-app GitHub updater card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(CardDark)
                .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SystemUpdate,
                        contentDescription = null,
                        tint = AccentCyan,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Оновлення з GitHub",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = updateStatus,
                            color = TextMuted,
                            fontSize = 11.sp
                        )
                    }
                }
                TextButton(onClick = { showTokenInput = !showTokenInput }) {
                    Text(
                        text = if (showTokenInput) "Сховати" else "Токен",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }
            }

            if (showTokenInput) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = githubToken,
                    onValueChange = {
                        githubToken = it
                        AppUpdater.saveToken(context, it)
                    },
                    label = { Text("GitHub token (для приватного репо)", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (isDownloadingUpdate) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier.fillMaxWidth(),
                    color = AccentCyan
                )
            }

            Spacer(Modifier.height(10.dp))

            val pendingRelease = availableRelease
            if (pendingRelease != null && !isDownloadingUpdate) {
                Button(
                    onClick = {
                        isDownloadingUpdate = true
                        downloadProgress = 0f
                        updateStatus = "Завантаження ${pendingRelease.apkName}..."
                        coroutineScope.launch {
                            val res = AppUpdater.downloadApk(
                                context = context,
                                release = pendingRelease,
                                token = githubToken,
                                onProgress = { p -> downloadProgress = p }
                            )
                            isDownloadingUpdate = false
                            res.onSuccess { file ->
                                updateStatus = "Відкриваю інсталятор..."
                                val started = AppUpdater.installApk(context, file)
                                if (!started) {
                                    updateStatus = "Дозволь встановлення з цього додатка та натисни ще раз"
                                }
                            }.onFailure { err ->
                                updateStatus = "Помилка: ${err.message}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentGreen,
                        contentColor = Color.White
                    )
                ) {
                    Text(
                        text = "Встановити ${pendingRelease.tagName}",
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                OutlinedButton(
                    onClick = {
                        isCheckingUpdate = true
                        updateStatus = "Перевіряю GitHub..."
                        coroutineScope.launch {
                            val result = AppUpdater.checkLatestRelease(
                                currentVersion = BuildConfig.VERSION_NAME,
                                token = githubToken
                            )
                            isCheckingUpdate = false
                            when (result) {
                                is UpdateCheckResult.UpdateAvailable -> {
                                    availableRelease = result.release
                                    updateStatus = "Доступна нова версія: ${result.release.tagName}"
                                }
                                is UpdateCheckResult.UpToDate -> {
                                    availableRelease = null
                                    updateStatus = "Актуальна версія (v${result.currentVersion})"
                                }
                                is UpdateCheckResult.NeedsAuthOrPublic -> {
                                    availableRelease = null
                                    updateStatus = result.message
                                    showTokenInput = true
                                }
                                is UpdateCheckResult.Error -> {
                                    availableRelease = null
                                    updateStatus = result.message
                                }
                            }
                        }
                    },
                    enabled = !isCheckingUpdate && !isDownloadingUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = if (isCheckingUpdate) "Перевірка..." else "Перевірити оновлення",
                        color = Color.White
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Expandable diagnostics log + 1-tap fan command test
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(CardDark)
                .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showLogs = !showLogs },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Лог OBD2 (${state.logs.size})",
                    color = TextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Icon(
                    imageVector = if (showLogs) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = TextMuted
                )
            }
            if (state.connectionState == ConnectionState.CONNECTED) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        showLogs = true
                        sendServiceAction(FanControlService.ACTION_TEST_FAN)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Тест команд вентилятора (7E2 / 7E3)",
                        color = AccentCyan,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (showLogs) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (state.logs.isEmpty()) "Поки порожньо" else state.logs.joinToString("\n"),
                    color = Color(0xFFB6C2CF),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Full shutdown / exit button
        Button(
            onClick = {
                val exitIntent = Intent(context, FanControlService::class.java)
                    .setAction(FanControlService.ACTION_EXIT)
                context.startService(exitIntent)
                (context as? Activity)?.finishAffinity()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF2D1618),
                contentColor = AccentRed
            )
        ) {
            Icon(
                imageVector = Icons.Rounded.ExitToApp,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Зупинити службу і вийти",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
private fun MetricCard(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    accent: Color
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(CardDark)
            .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(text = label, color = TextMuted, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = value,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 20.sp
        )
    }
}
