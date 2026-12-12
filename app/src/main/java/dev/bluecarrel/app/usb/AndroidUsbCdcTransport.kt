package dev.bluecarrel.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume

/** Summary of a USB-attached candidate reader for the picker and Firmware UI. */
data class UsbReaderInfo(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val isRomJtagSerial: Boolean,
    val isEspressif: Boolean,
    val hasPermission: Boolean,
) {
    /** True when this USB device is a supported Espressif reader (ESP32-S3 or ESP32-C3). */
    val isSupported: Boolean
        get() = isEspressif

    /** Best-effort MCU hint parsed from USB product string when explicit (e.g. `"ESP32-C3"`), else null. */
    val hintedChip: EspChip?
        get() {
            val name = productName?.lowercase() ?: return null
            return when {
                "esp32-c3" in name || "esp32c3" in name -> EspChip.ESP32_C3
                "esp32-s3" in name || "esp32s3" in name -> EspChip.ESP32_S3
                else -> null
            }
        }

    /** Human-readable supported model name, or null for unsupported USB serial devices. */
    val supportedModelName: String?
        get() = if (isSupported) {
            hintedChip?.let { "Espressif Reader (${it.displayName})" } ?: "Espressif Reader (ESP32-S3 / C3)"
        } else null

    val displayTitle: String
        get() = productName?.takeIf { it.isNotBlank() } ?: supportedModelName ?: "USB serial device"

    val subtitle: String
        get() = buildString {
            append("%04X:%04X".format(vendorId, productId))
            when {
                isRomJtagSerial -> append(" · ESP32-S3 / C3 · bootloader ready")
                isSupported -> append(" · Espressif reader (${hintedChip?.displayName ?: "ESP32-S3 / C3"})")
                else -> append(" · unsupported device")
            }
        }

    val label: String
        get() = buildString {
            append(displayTitle)
            append(" (%04X:%04X)".format(vendorId, productId))
            if (isRomJtagSerial) append(" · bootloader ready")
        }
}

/**
 * Android USB Host (OTG) CDC-ACM transport for Espressif ESP32-S3 and ESP32-C3 devices.
 *
 * Supports both:
 * - Native ESP32-S3 / ESP32-C3 USB Serial/JTAG (`0x303A:0x1001`, ROM bootloader & stock readers)
 * - TinyUSB CDC (`0x303A:*`, e.g. Bluecarrel's running firmware), automatically
 *   performing a 1200-baud touch to reboot into `0x303A:0x1001` ROM download mode.
 */
class AndroidUsbCdcTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val ctrlInterface: UsbInterface?,
    private val dataInterface: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
    override val isUsbJtagSerial: Boolean,
) : UsbSerialTransport {

    private val ctrlIndex: Int = ctrlInterface?.id ?: dataInterface.id

    override fun write(data: ByteArray, timeoutMs: Int) {
        var offset = 0
        while (offset < data.size) {
            val len = minOf(data.size - offset, 4096)
            val written = connection.bulkTransfer(epOut, data, offset, len, timeoutMs)
            if (written <= 0) {
                throw IOException("USB bulk write failed (sent $offset/${data.size}, rc=$written)")
            }
            offset += written
        }
    }

    override fun read(maxBytes: Int, timeoutMs: Int): ByteArray {
        val buf = ByteArray(maxBytes.coerceIn(64, 16384))
        val n = connection.bulkTransfer(epIn, buf, buf.size, timeoutMs.coerceAtLeast(10))
        return if (n > 0) buf.copyOf(n) else ByteArray(0)
    }

    override fun drainInput(maxWaitMs: Int) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        val buf = ByteArray(512)
        while (System.currentTimeMillis() < deadline) {
            val n = connection.bulkTransfer(epIn, buf, buf.size, 15)
            if (n <= 0) break
        }
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        val value = (if (dtr) 0x01 else 0x00) or (if (rts) 0x02 else 0x00)
        connection.controlTransfer(
            0x21, // Host-to-device | Class | Interface
            0x22, // SET_CONTROL_LINE_STATE
            value,
            ctrlIndex,
            null,
            0,
            1000,
        )
    }

    override fun setBaudRate(baud: Int) {
        val coding = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(baud)
            .put(0) // 1 stop bit
            .put(0) // no parity
            .put(8) // 8 data bits
            .array()
        connection.controlTransfer(
            0x21, // Host-to-device | Class | Interface
            0x20, // SET_LINE_CODING
            0,
            ctrlIndex,
            coding,
            coding.size,
            1000,
        )
    }

    override fun sleepMs(ms: Long) {
        Thread.sleep(ms)
    }

    override fun close() {
        runCatching { connection.releaseInterface(dataInterface) }
        if (ctrlInterface != null && ctrlInterface.id != dataInterface.id) {
            runCatching { connection.releaseInterface(ctrlInterface) }
        }
        runCatching { connection.close() }
    }

    companion object {
        const val ESPRESSIF_VID = 0x303A
        const val ESP32_S3_USB_JTAG_PID = 0x1001
        private const val ACTION_USB_PERMISSION = "dev.bluecarrel.app.USB_FLASH_PERMISSION"

        /** Pure helper for device-support checks (ESP32-S3 / Xteink X4 Pro CDC-ACM). */
        fun isSupportedReader(vendorId: Int, productId: Int, hasCdcAcm: Boolean): Boolean =
            hasCdcAcm && vendorId == ESPRESSIF_VID && productId >= 0

        /** Parsed response to a `CMD:USB_PAIR` handoff over the reader's USB-Serial/JTAG console. */
        data class UsbPairOffer(
            val bleAddress: String,
            val deviceId: String,
            val name: String,
            val protocolVersion: Int,
        )

        private val BLE_MAC_RE = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

        /**
         * Parses a single `USB_PAIR:{...}` line emitted by Bluecarrel firmware on USB serial,
         * or returns null for unrelated log lines or invalid/pre-v2 payloads.
         */
        fun parseUsbPairLine(line: String): UsbPairOffer? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("USB_PAIR:")) return null
            val jsonText = trimmed.removePrefix("USB_PAIR:").trim()
            val obj = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: return null
            val addr = obj.optString("ble_addr", "").trim().uppercase(java.util.Locale.US)
            if (!BLE_MAC_RE.matches(addr)) return null
            val proto = obj.optInt("protocol_version", 0)
            if (proto < 2) return null
            val deviceId = obj.optString("device_id", "").trim()
            val name = obj.optString("name", "").trim().ifBlank { "Bluecarrel" }
            return UsbPairOffer(
                bleAddress = addr,
                deviceId = deviceId,
                name = name,
                protocolVersion = proto,
            )
        }

        /**
         * Sends `CMD:USB_PAIR` to a running Bluecarrel reader over USB-C serial so the reader
         * opens its pairing window and returns its public BLE MAC address without scanning.
         */
        suspend fun requestUsbPairing(
            context: Context,
            preferredDeviceName: String? = null,
            waitForDeviceMs: Long = 12_000L,
            onStatus: (String) -> Unit = {},
        ): UsbPairOffer {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IOException("This phone does not support USB Host (OTG)")

            onStatus("Waiting for reader on USB-C…")
            val deviceDeadline = System.currentTimeMillis() + waitForDeviceMs
            var device: UsbDevice? = null
            while (System.currentTimeMillis() < deviceDeadline) {
                device = pickSupportedDevice(mgr, preferredDeviceName)
                if (device != null) break
                delay(250)
            }
            val target = device ?: throw IOException(
                "No supported Espressif reader found on USB-C. Keep the reader awake and plugged in."
            )
            if (!ensurePermission(context, mgr, target)) {
                throw IOException("USB permission was denied")
            }

            onStatus("Opening Bluetooth pairing on the reader…")
            return withContext(Dispatchers.IO) {
                openRaw(mgr, target).use { transport ->
                    transport.setBaudRate(115200)
                    // Assert DTR with RTS deasserted: keeps ESP32-S3 out of reset while
                    // signaling an active host terminal to HWCDC / TinyUSB CDC.
                    transport.setDtrRts(dtr = true, rts = false)
                    try {
                        transport.sleepMs(150)
                        transport.drainInput(200)

                        val cmd = "CMD:USB_PAIR\n".toByteArray(Charsets.UTF_8)
                        val lineBuf = StringBuilder()
                        val deadline = System.currentTimeMillis() + 10_000L
                        var lastSendAt = 0L
                        var lastErr: String? = null

                        while (System.currentTimeMillis() < deadline) {
                            val now = System.currentTimeMillis()
                            if (now - lastSendAt >= 1_200L) {
                                transport.write(cmd, 1000)
                                lastSendAt = now
                            }
                            val chunk = transport.read(512, 200)
                            if (chunk.isNotEmpty()) {
                                lineBuf.append(String(chunk, Charsets.UTF_8))
                                while (true) {
                                    val nl = lineBuf.indexOf('\n')
                                    if (nl < 0) break
                                    val line = lineBuf.substring(0, nl).trim()
                                    lineBuf.delete(0, nl + 1)
                                    parseUsbPairLine(line)?.let { return@use it }
                                    if (line.startsWith("USB_PAIR_ERR:")) {
                                        lastErr = line.removePrefix("USB_PAIR_ERR:").trim()
                                    }
                                }
                                if (lineBuf.length > 4096) {
                                    lineBuf.delete(0, lineBuf.length - 1024)
                                }
                            }
                        }
                        throw IOException(
                            lastErr?.let { "Reader could not open Bluetooth pairing ($it)" }
                                ?: "Reader did not respond to USB pairing (requires Bluecarrel firmware 20261209+)"
                        )
                    } finally {
                        runCatching { transport.setDtrRts(dtr = false, rts = false) }
                    }
                }
            }
        }

        /** Lists connected USB devices that expose a CDC-ACM interface (supported Espressif first). */
        fun findCandidateReaders(context: Context): List<UsbReaderInfo> {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
            return mgr.deviceList.values
                .filter { hasCdcAcmInterfaces(it) }
                .sortedWith(
                    compareByDescending<UsbDevice> { it.vendorId == ESPRESSIF_VID && it.productId == ESP32_S3_USB_JTAG_PID }
                        .thenByDescending { it.vendorId == ESPRESSIF_VID }
                )
                .map { dev ->
                    UsbReaderInfo(
                        deviceName = dev.deviceName,
                        vendorId = dev.vendorId,
                        productId = dev.productId,
                        productName = runCatching { dev.productName }.getOrNull(),
                        isRomJtagSerial = dev.vendorId == ESPRESSIF_VID && dev.productId == ESP32_S3_USB_JTAG_PID,
                        isEspressif = dev.vendorId == ESPRESSIF_VID,
                        hasPermission = mgr.hasPermission(dev),
                    )
                }
        }

        /**
         * Requests Android USB Host permission for the chosen supported [deviceName]
         * so an unpaired user can explicitly connect to a supported USB reader from the picker.
         */
        suspend fun requestPermission(context: Context, deviceName: String): Boolean {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
            val device = mgr.deviceList.values.firstOrNull {
                it.deviceName == deviceName &&
                    isSupportedReader(it.vendorId, it.productId, hasCdcAcmInterfaces(it))
            } ?: return false
            return ensurePermission(context, mgr, device)
        }

        /**
         * Opens the connected supported reader for flashing, requesting Android USB permission if
         * needed. If the reader is currently running TinyUSB CDC (`0x303A` with PID != `0x1001`),
         * triggers a 1200-baud bootloader reboot and waits for `0x303A:0x1001` to appear.
         */
        suspend fun openForFlashing(
            context: Context,
            preferredDeviceName: String? = null,
            onStatus: (UsbFlashProgress) -> Unit = {},
        ): AndroidUsbCdcTransport {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IOException("This phone does not support USB Host (OTG)")

            var device = pickSupportedDevice(mgr, preferredDeviceName)
                ?: throw IOException(
                    "No supported Espressif reader found on USB. Wake the reader and connect it with a USB-C data cable."
                )

            if (!ensurePermission(context, mgr, device)) {
                throw IOException("USB permission was denied")
            }

            // If running TinyUSB CDC (e.g. Bluecarrel or Arduino-ESP32 firmware), touch 1200 baud
            // to reboot into the native ESP32-S3 / ESP32-C3 USB-Serial/JTAG ROM bootloader (0x303A:0x1001).
            if (device.vendorId == ESPRESSIF_VID && device.productId != ESP32_S3_USB_JTAG_PID) {
                onStatus(UsbFlashProgress(UsbFlashPhase.CONNECTING, "Rebooting reader into USB bootloader…"))
                withContext(Dispatchers.IO) {
                    runCatching {
                        openRaw(mgr, device).use { tiny ->
                            tiny.setBaudRate(1200)
                            tiny.setDtrRts(dtr = false, rts = false)
                            tiny.sleepMs(150)
                        }
                    }
                }
                val romDev = waitForRomDevice(mgr, timeoutMs = 8_000L)
                if (romDev != null) {
                    device = romDev
                    if (!ensurePermission(context, mgr, device)) {
                        throw IOException("USB permission was denied for the ESP32 bootloader")
                    }
                } else {
                    // Re-check whatever supported device is present (it may already respond to SYNC).
                    device = pickSupportedDevice(mgr, preferredDeviceName)
                        ?: throw IOException(
                            "Reader disconnected while entering bootloader. Keep it awake and try again."
                        )
                    if (!ensurePermission(context, mgr, device)) {
                        throw IOException("USB permission was denied")
                    }
                }
            }

            return withContext(Dispatchers.IO) {
                openRaw(mgr, device).also { t ->
                    t.setBaudRate(115200)
                }
            }
        }

        private fun pickSupportedDevice(mgr: UsbManager, preferredDeviceName: String? = null): UsbDevice? {
            val supported = mgr.deviceList.values
                .filter { isSupportedReader(it.vendorId, it.productId, hasCdcAcmInterfaces(it)) }
            if (preferredDeviceName != null) {
                supported.firstOrNull { it.deviceName == preferredDeviceName }?.let { return it }
            }
            return supported
                .sortedByDescending { it.productId == ESP32_S3_USB_JTAG_PID }
                .firstOrNull()
        }

        private suspend fun waitForRomDevice(mgr: UsbManager, timeoutMs: Long): UsbDevice? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val rom = mgr.deviceList.values.firstOrNull {
                    it.vendorId == ESPRESSIF_VID &&
                        it.productId == ESP32_S3_USB_JTAG_PID &&
                        hasCdcAcmInterfaces(it)
                }
                if (rom != null) return rom
                delay(200)
            }
            return null
        }

        private suspend fun ensurePermission(context: Context, mgr: UsbManager, device: UsbDevice): Boolean {
            if (mgr.hasPermission(device)) return true
            val appCtx = context.applicationContext
            val granted = withTimeoutOrNull(30_000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(ctx: Context?, intent: Intent?) {
                            if (intent?.action != ACTION_USB_PERMISSION) return
                            val target: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                            } else {
                                @Suppress("DEPRECATION")
                                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                            }
                            if (target != null && target.deviceId != device.deviceId) return
                            runCatching { appCtx.unregisterReceiver(this) }
                            val ok = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                            if (cont.isActive) cont.resume(ok)
                        }
                    }
                    ContextCompat.registerReceiver(
                        appCtx,
                        receiver,
                        IntentFilter(ACTION_USB_PERMISSION),
                        ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                    cont.invokeOnCancellation { runCatching { appCtx.unregisterReceiver(receiver) } }

                    val permIntent = Intent(ACTION_USB_PERMISSION).setPackage(appCtx.packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                    val pi = PendingIntent.getBroadcast(appCtx, device.deviceId, permIntent, flags)
                    mgr.requestPermission(device, pi)
                }
            }
            return granted == true || mgr.hasPermission(device)
        }

        private fun openRaw(mgr: UsbManager, device: UsbDevice): AndroidUsbCdcTransport {
            val (ctrl, data, epIn, epOut) = findCdcAcmEndpoints(device)
                ?: throw IOException("USB device ${device.deviceName} has no CDC-ACM serial endpoints")
            val conn = mgr.openDevice(device)
                ?: throw IOException("Could not open USB device ${device.deviceName}")
            if (ctrl != null && ctrl.id != data.id) {
                if (!conn.claimInterface(ctrl, true)) {
                    conn.close()
                    throw IOException("Could not claim USB CDC control interface")
                }
            }
            if (!conn.claimInterface(data, true)) {
                if (ctrl != null && ctrl.id != data.id) runCatching { conn.releaseInterface(ctrl) }
                conn.close()
                throw IOException("Could not claim USB CDC data interface")
            }
            val isJtag = device.vendorId == ESPRESSIF_VID && device.productId == ESP32_S3_USB_JTAG_PID
            return AndroidUsbCdcTransport(conn, ctrl, data, epIn, epOut, isJtag)
        }

        private data class CdcEndpoints(
            val ctrl: UsbInterface?,
            val data: UsbInterface,
            val epIn: UsbEndpoint,
            val epOut: UsbEndpoint,
        )

        private fun hasCdcAcmInterfaces(device: UsbDevice): Boolean =
            findCdcAcmEndpoints(device) != null

        private fun findCdcAcmEndpoints(device: UsbDevice): CdcEndpoints? {
            var ctrl: UsbInterface? = null
            var data: UsbInterface? = null
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null

            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_COMM && ctrl == null) {
                    ctrl = intf
                }
                if (intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && data == null) {
                    var inEp: UsbEndpoint? = null
                    var outEp: UsbEndpoint? = null
                    for (e in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                            if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                        }
                    }
                    if (inEp != null && outEp != null) {
                        data = intf
                        epIn = inEp
                        epOut = outEp
                    }
                }
            }
            if (data != null && epIn != null && epOut != null) {
                return CdcEndpoints(ctrl, data, epIn, epOut)
            }
            return null
        }
    }
}
