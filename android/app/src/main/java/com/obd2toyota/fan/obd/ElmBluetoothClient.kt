package com.obd2toyota.fan.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class ElmBluetoothClient {
    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    val isConnected: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    fun connect(address: String, adapter: BluetoothAdapter): List<String> {
        close()
        val device: BluetoothDevice = adapter.getRemoteDevice(address)

        val logs = mutableListOf<String>()
        var lastError: Exception? = null

        // Try multiple RFCOMM methods (reflection channel 1 is the classic fix for ELM327 clones on Samsung/Android 12+)
        val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "SPP secure" to {
                device.createRfcommSocketToServiceRecord(ToyotaFanProtocol.SPP_UUID)
            },
            "SPP insecure" to {
                device.createInsecureRfcommSocketToServiceRecord(ToyotaFanProtocol.SPP_UUID)
            },
            "RFCOMM ch1 (reflection)" to {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            },
            "RFCOMM ch1 insecure (reflection)" to {
                val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(device, 1) as BluetoothSocket
            }
        )

        for ((label, createSocket) in attempts) {
            var candidate: BluetoothSocket? = null
            try {
                candidate = createSocket()
                candidate.connect()
                socket = candidate
                input = candidate.inputStream
                output = candidate.outputStream
                logs.add("RFCOMM з’єднано ($label)")
                break
            } catch (e: Exception) {
                lastError = e
                try {
                    candidate?.close()
                } catch (_: Exception) {
                }
                logs.add("$label: ${e.message}")
                Thread.sleep(250)
            }
        }

        if (socket == null || !socket!!.isConnected) {
            val details = logs.joinToString(" | ")
            throw IOException("Не вдалося підключитися до OBD2: ${lastError?.message} [$details]")
        }

        // Give cheap ELM327 clones a short moment to settle before sending commands
        Thread.sleep(350)
        // Wake adapter gently without ATZ (ATZ often drops BT on v1.5 clones)
        val ati = sendCommand("ATI", timeoutMs = 2000)
        logs.add("ATI -> ${ati.ifBlank { "(порожньо)" }}")

        for (cmd in ToyotaFanProtocol.INIT_COMMANDS) {
            val resp = sendCommand(cmd, timeoutMs = 1500)
            logs.add("$cmd -> ${resp.ifBlank { "OK" }}")
        }
        return logs
    }

    @Synchronized
    fun sendCommand(command: String, timeoutMs: Long = 2000): String {
        val out = output ?: throw IOException("Порт не відкритий")
        val inp = input ?: throw IOException("Порт не відкритий")

        // Drain stale bytes if any
        try {
            while (inp.available() > 0) {
                inp.read()
            }
        } catch (_: Exception) {
        }

        out.write("$command\r".toByteArray(Charsets.US_ASCII))
        out.flush()

        val buffer = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        val temp = ByteArray(256)
        var gotPrompt = false

        while (System.currentTimeMillis() < deadline) {
            val available = try {
                inp.available()
            } catch (_: IOException) {
                break
            }
            if (available > 0) {
                val readCount = inp.read(temp, 0, minOf(available, temp.size))
                if (readCount > 0) {
                    val chunk = String(temp, 0, readCount, Charsets.US_ASCII)
                    buffer.append(chunk)
                    if (buffer.indexOf('>') >= 0) {
                        gotPrompt = true
                        break
                    }
                }
            } else {
                Thread.sleep(25)
            }
        }

        // If ELM327 didn't return '>' yet, send a brief pause + drain to avoid "STOPPED" spam on next command
        if (!gotPrompt) {
            Thread.sleep(150)
            try {
                while (inp.available() > 0) {
                    val n = inp.read(temp, 0, minOf(inp.available(), temp.size))
                    if (n > 0) buffer.append(String(temp, 0, n, Charsets.US_ASCII))
                }
            } catch (_: Exception) {
            }
        }

        return buffer.toString()
            .replace(">", "")
            .replace("\r", "\n")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(command, ignoreCase = true) }
            .joinToString("\n")
    }

    fun close() {
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            output?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        input = null
        output = null
        socket = null
    }
}
