package com.obd2toyota.fan.obd

import java.util.UUID

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

enum class FanMode(val label: String, val speedLevel: Int?) {
    AUTO("AUTO", 0),
    EARLY_AUTO("Раніше AUTO", null),
    MAX("MAX (6)", 6),
    MANUAL_1("1", 1),
    MANUAL_2("2", 2),
    MANUAL_3("3", 3),
    MANUAL_4("4", 4),
    MANUAL_5("5", 5)
}

data class TelemetryState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val statusText: String = "Відключено",
    val deviceName: String = "OBD II",
    val deviceAddress: String = "",
    val fanMode: FanMode = FanMode.AUTO,
    val activeFanSpeed: Int = 0, // 0 = AUTO, 1..6 = manual override
    val earlyCoolingEnabled: Boolean = false,
    val earlyTempThresholdC: Int = 30,
    val batteryTempC: Float? = null,
    val voltageV: Float? = null,
    val lastEcuReply: String = "",
    val logs: List<String> = emptyList()
)

/**
 * OBD-II / ELM327 commands for Toyota Auris Touring Sports 1.8 Hybrid (2015, ZWE186 / Gen 3 platform).
 *
 * Note:
 * - HV Battery / Hybrid Control ECU listens on CAN 11-bit header 0x7E2 (responds on 0x7EA).
 * - Active test command 30 81 06 XX forces cooling fan speed (00 = AUTO/release, 01..06 = speed 1..6).
 * - Toyota ECUs automatically revert to AUTO after a few seconds unless keep-alive is resent.
 */
object ToyotaFanProtocol {
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B11FB")

    const val HV_ECU_REQUEST_HEADER = "7E2"
    const val HV_ECU_RESPONSE_FILTER = "7EA"

    // Gentle initialization commands (skips ATZ by default so ELM327 v1.5 clones stay connected)
    val INIT_COMMANDS = listOf(
        "ATE0",     // echo off
        "ATL0",     // linefeeds off
        "ATS1",     // spaces on (easier parsing)
        "ATH1",     // headers on
        "ATSP6",    // ISO 15765-4 CAN (11 bit ID, 500 kbaud)
        "ATCAF1",   // CAN auto-formatting on
        "ATST96",   // response timeout ~600 ms (reduces STOPPED errors)
        "ATSH $HV_ECU_REQUEST_HEADER",
        "ATCRA $HV_ECU_RESPONSE_FILTER"
    )

    /** Diagnostic probes to verify which exact ECU header/command activates the fan on this Auris. */
    val FAN_DIAG_PROBES: List<Pair<String, String>> = listOf(
        "7E2/7EA Mode 30 (fan 6)" to "ATSH 7E2|ATCRA 7EA|30 81 06 06",
        "7E2/7EA ExtDiag + Mode 30" to "ATSH 7E2|ATCRA 7EA|10 03|30 81 06 06",
        "7E3/7EB Mode 30 (fan 6)" to "ATSH 7E3|ATCRA 7EB|30 81 06 06",
        "7E2/7EA Restore header" to "ATSH 7E2|ATCRA 7EA"
    )

    /**
     * Build active-test command for HV battery cooling fan speed (0 = release to AUTO, 1..6 = speed).
     * Confirmed on Toyota Auris 1.8 Hybrid 2015 (ZWE186): ECU 7EA replies "7EA 02 70 81".
     * Appending "1" instructs ELM327 to return immediately after 1 response frame, avoiding STOPPED.
     */
    fun fanSpeedCommand(speed: Int): String {
        val clamped = speed.coerceIn(0, 6)
        return "30 81 06 %02X 1".format(clamped)
    }

    /** Check whether the ECU positively acknowledged the Mode 30 fan command (70 81). */
    fun isFanAck(raw: String): Boolean {
        return raw.contains("70 81", ignoreCase = true) || raw.contains("7081", ignoreCase = true)
    }

    /** Mode 21 PID 87 reads hybrid battery temperature sensors on Gen 3 Toyota hybrids. */
    const val BATTERY_TEMP_COMMAND = "2187"

    /** Adapter supply voltage readout. */
    const val VOLTAGE_COMMAND = "ATRV"

    /** Parse ATRV reply such as "14.2V" into Float. */
    fun parseVoltage(raw: String): Float? {
        val match = Regex("""(\d+(?:\.\d+)?)\s*V""", RegexOption.IGNORE_CASE).find(raw)
        return match?.groupValues?.getOrNull(1)?.toFloatOrNull()
    }

    /**
     * Parse HV battery temperature from Mode 21 PID 87 reply (Toyota Auris / Prius Gen 3, header 7E2).
     * Exact formula (Celsius): ((HI * 256 + LO) * 255.9 / 65535) - 50.0
     * Layout after "61 87":
     *   A,B = intake air temp
     *   C,D = TB1 (battery sensor 1)
     *   E,F = TB2 (battery sensor 2)
     *   G,H = TB3 (battery sensor 3)
     * Returns max(TB1, TB2, TB3) — or null if the response is incomplete/invalid (no bogus -40 fallback).
     */
    fun parseBatteryTemp(raw: String): Float? {
        return parseBatteryTempsDetailed(raw)?.maxPackTempC
    }

    data class BatteryTemps(
        val intakeC: Float?,
        val tb1C: Float?,
        val tb2C: Float?,
        val tb3C: Float?
    ) {
        val maxPackTempC: Float?
            get() = listOfNotNull(tb1C, tb2C, tb3C).maxOrNull() ?: intakeC
    }

    fun parseBatteryTempsDetailed(raw: String): BatteryTemps? {
        if (raw.contains("STOPPED", ignoreCase = true) || raw.contains("NO DATA", ignoreCase = true)) {
            return null
        }
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val bytes = mutableListOf<Int>()
        for (line in lines) {
            val tokens = line.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) continue
            val startIdx = if (tokens[0].matches(Regex("[0-9A-Fa-f]{3}"))) 1 else 0
            val hexTokens = tokens.drop(startIdx).mapNotNull { it.toIntOrNull(16) }
            if (hexTokens.isEmpty()) continue
            val pci = hexTokens[0]
            when (pci shr 4) {
                0 -> bytes.addAll(hexTokens.drop(1).take(pci and 0x0F))
                1 -> bytes.addAll(hexTokens.drop(2))
                2 -> bytes.addAll(hexTokens.drop(1))
            }
        }
        val idx = bytes.windowed(2).indexOfFirst { it[0] == 0x61 && it[1] == 0x87 }
        if (idx < 0) return null
        val payload = bytes.drop(idx + 2)
        if (payload.size < 8) return null

        fun decodePair(offset: Int): Float? {
            if (offset + 1 >= payload.size) return null
            val raw16 = (payload[offset] shl 8) or payload[offset + 1]
            val celsius = (raw16 * 255.9f / 65535f) - 50f
            return if (celsius in -30f..85f) celsius else null
        }

        val temps = BatteryTemps(
            intakeC = decodePair(0), // A, B
            tb1C = decodePair(2),    // C, D
            tb2C = decodePair(4),    // E, F
            tb3C = decodePair(6)     // G, H
        )
        return if (temps.maxPackTempC != null) temps else null
    }
}
