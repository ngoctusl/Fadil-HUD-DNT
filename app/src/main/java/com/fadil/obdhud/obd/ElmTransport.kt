package com.fadil.obdhud.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

interface ElmTransport {
    val isConnected: Boolean
    @Throws(IOException::class)
    fun connect()
    @Throws(IOException::class)
    fun sendCommand(command: String, timeoutMs: Long = 2500L): String
    fun close()
}

/**
 * Kết nối Bluetooth Classic SPP (ưu tiên cho ELM327 V1.5 PIC18F25K80).
 * Có cơ chế fallback insecure RFCOMM cho các đầu Android FYT/UIS7862.
 */
class BluetoothSppTransport(
    private val context: Context,
    private val macAddress: String
) : ElmTransport {

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override val isConnected: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    override fun connect() {
        close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Chưa cấp quyền Bluetooth — vui lòng cấp quyền trong Cài đặt")
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter = btManager?.adapter
            ?: throw IOException("Thiết bị không hỗ trợ Bluetooth")
        if (!adapter.isEnabled) {
            throw IOException("Bluetooth đang tắt")
        }
        val normalizedMac = macAddress.trim().uppercase()
        if (!BluetoothAdapter.checkBluetoothAddress(normalizedMac)) {
            throw IOException("Địa chỉ Bluetooth không hợp lệ: $macAddress")
        }
        val device = try {
            adapter.getRemoteDevice(normalizedMac)
        } catch (se: SecurityException) {
            throw IOException("Thiếu quyền Bluetooth — vui lòng cấp quyền trong Cài đặt", se)
        }
        runCatching { adapter.cancelDiscovery() }

        var secure: BluetoothSocket? = null
        val connectedSocket = try {
            secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
            secure.connect()
            secure
        } catch (firstErr: SecurityException) {
            runCatching { secure?.close() }
            throw IOException("Thiếu quyền Bluetooth — vui lòng cấp quyền trong Cài đặt", firstErr)
        } catch (firstErr: IOException) {
            // Đóng sạch secure socket thất bại trước khi fallback để tránh rò rỉ file descriptor RFCOMM
            runCatching { secure?.close() }
            var insecure: BluetoothSocket? = null
            try {
                // Fallback cho một số đầu Android ô tô FYT/UIS7862 không chấp nhận secure RFCOMM với ELM327
                insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                insecure.connect()
                insecure
            } catch (secondErr: Exception) {
                runCatching { insecure?.close() }
                if (secondErr is IOException) throw secondErr
                throw IOException("Không kết nối được Bluetooth ELM327", secondErr)
            }
        }

        socket = connectedSocket
        input = connectedSocket.inputStream
        output = connectedSocket.outputStream
    }

    override fun sendCommand(command: String, timeoutMs: Long): String {
        val out = output ?: throw IOException("Bluetooth chưa kết nối")
        val inp = input ?: throw IOException("Bluetooth chưa kết nối")

        // Xả bộ đệm cũ an toàn (có giới hạn tối đa để tránh treo nếu ELM327 phát nhiễu liên tục)
        drainInputBuffer(inp)

        out.write((command.trim() + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        return readUntilPrompt(inp, timeoutMs)
    }

    override fun close() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/**
 * Kết nối dự phòng Wi-Fi ELM327 qua TCP Socket (mặc định 192.168.0.10:35000).
 */
class WifiTcpTransport(
    private val host: String,
    private val port: Int
) : ElmTransport {

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override val isConnected: Boolean
        get() = socket?.isConnected == true && socket?.isClosed == false

    override fun connect() {
        close()
        val s = Socket()
        try {
            s.connect(InetSocketAddress(host, port), 4000)
            s.soTimeout = 2500
            socket = s
            input = s.getInputStream()
            output = s.getOutputStream()
        } catch (e: Exception) {
            runCatching { s.close() }
            if (e is IOException) throw e
            throw IOException("Không kết nối được Wi-Fi ELM327", e)
        }
    }

    override fun sendCommand(command: String, timeoutMs: Long): String {
        val out = output ?: throw IOException("Wi-Fi ELM327 chưa kết nối")
        val inp = input ?: throw IOException("Wi-Fi ELM327 chưa kết nối")

        drainInputBuffer(inp)

        out.write((command.trim() + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()

        return readUntilPrompt(inp, timeoutMs)
    }

    override fun close() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}

private fun drainInputBuffer(inp: InputStream) {
    val trash = ByteArray(256)
    var drained = 0
    val deadline = System.currentTimeMillis() + 150L
    while (drained < 4096 && System.currentTimeMillis() < deadline) {
        val avail = inp.available()
        if (avail <= 0) break
        val n = inp.read(trash, 0, minOf(avail, trash.size))
        if (n <= 0) break
        drained += n
    }
}

private fun readUntilPrompt(inp: InputStream, timeoutMs: Long): String {
    val sb = StringBuilder()
    val deadline = System.currentTimeMillis() + timeoutMs
    val buffer = ByteArray(256)

    while (System.currentTimeMillis() < deadline) {
        val available = inp.available()
        if (available > 0) {
            val readCount = inp.read(buffer, 0, minOf(available, buffer.size))
            if (readCount == -1) throw IOException("ELM327 đã ngắt luồng dữ liệu")
            val chunk = String(buffer, 0, readCount, Charsets.US_ASCII)
            sb.append(chunk)
            if (sb.indexOf(">") >= 0 || sb.length >= 4096) {
                break
            }
        } else {
            try {
                Thread.sleep(15)
            } catch (_: InterruptedException) {
                break
            }
        }
    }
    if (sb.isEmpty()) {
        throw IOException("Quá thời gian chờ phản hồi ELM327")
    }
    return sb.toString()
        .replace(">", "")
        .replace("\r", "\n")
        .trim()
}
