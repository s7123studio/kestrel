package dev.kestrel.linux.system

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dev.kestrel.linux.bridge.UsbAttachedDevice
import java.security.MessageDigest

/**
 * Bidirectional Android <-> Debian clipboard synchronizer with SHA-256 anti-loop guard.
 */
class ClipboardBridge(context: Context) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    @Volatile
    private var lastAppliedHash: String = ""

    fun applyFromGuest(text: String): Boolean {
        val hash = sha256(text)
        if (hash == lastAppliedHash) return false
        lastAppliedHash = hash
        clipboard.setPrimaryClip(ClipData.newPlainText("Kestrel Guest", text))
        return true
    }

    fun readForGuest(): Pair<String, String>? {
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(null)?.toString() ?: return null
        val hash = sha256(text)
        if (hash == lastAppliedHash) return null
        lastAppliedHash = hash
        return text to hash
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * Advertises Kestrel's SSH Pocket Server on the LAN via Android NsdManager (mDNS / Bonjour)
 * so VS Code / Cursor Remote-SSH discovers `kestrel.local` automatically.
 */
class PocketServerMdnsAdvertiser(context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var regListener: NsdManager.RegistrationListener? = null

    fun advertiseSsh(port: Int = 2222) {
        stop()
        val info = NsdServiceInfo().apply {
            serviceName = "Kestrel-Linux"
            serviceType = "_ssh._tcp."
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
        }
        regListener = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    fun stop() {
        regListener?.let { runCatching { nsd.unregisterService(it) } }
        regListener = null
    }
}

/**
 * Enumerates attached USB OTG peripherals for Kestrel's dual-mode USB/IP + Serial PTY bridge.
 */
class UsbOtgBridgeManager(context: Context) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    fun listDevices(guestHasVhciHcd: Boolean): List<UsbAttachedDevice> {
        return usbManager.deviceList.values.map { dev: UsbDevice ->
            val transport = if (guestHasVhciHcd) "usbip" else "serial_pty"
            UsbAttachedDevice(
                busId = dev.deviceName,
                vendorId = dev.vendorId,
                productId = dev.productId,
                name = dev.productName ?: "USB %04X:%04X".format(dev.vendorId, dev.productId),
                transportMode = transport,
                attached = usbManager.hasPermission(dev),
            )
        }
    }
}
