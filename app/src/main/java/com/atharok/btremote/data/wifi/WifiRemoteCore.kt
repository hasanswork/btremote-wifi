package com.atharok.btremote.data.wifi

import android.bluetooth.BluetoothClass.Device
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import androidx.compose.runtime.mutableStateListOf
import com.atharok.btremote.common.utils.KEYBOARD_REPORT_ID
import com.atharok.btremote.common.utils.MOUSE_REPORT_ID
import com.atharok.btremote.common.utils.REMOTE_REPORT_ID
import com.atharok.btremote.common.utils.isMacAddress
import com.atharok.btremote.domain.entities.DeviceEntity
import com.atharok.btremote.domain.entities.DeviceHidConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi transport that stands in for the Bluetooth HID profile.
 *
 * The rest of the app still builds HID reports (remote, keyboard, mouse). This class turns each
 * report into a command for an "Air TV Receiver" running on the TV and sends it over a TCP
 * connection on the local network (see https://github.com/hasanswork/airtv-remote for the
 * receiver and the protocol). A TV is shown to the app as a "device" with a made-up, stable
 * address in MAC format, because the app identifies devices by MAC address.
 */
class WifiRemoteCore(private val context: Context) {

    data class Tv(val id: String, val name: String, val host: String, val port: Int, val token: String)
    class PairRequest(val deviceName: String, val wrongCode: Boolean)

    private val prefs = context.getSharedPreferences("wifi_link", Context.MODE_PRIVATE)
    private val saved = LinkedHashMap<String, Tv>() // address -> paired TV
    private val found = ConcurrentHashMap<String, Tv>() // address -> TV seen on the network
    private val main = Handler(Looper.getMainLooper())
    private val keys = Handler(HandlerThread("wifi-keys").apply { start() }.looper)

    val scannedDevices = mutableStateListOf<DeviceEntity>()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning
    private val _registered = MutableStateFlow(false)
    val registered: StateFlow<Boolean> = _registered
    private val _state = MutableStateFlow(DeviceHidConnectionState())
    val state: StateFlow<DeviceHidConnectionState> = _state
    private val _pairRequest = MutableStateFlow<PairRequest?>(null)
    val pairRequest: StateFlow<PairRequest?> = _pairRequest

    /** True while the TV is actually answering; false while the link is (re)connecting. */
    private val _online = MutableStateFlow(false)
    val online: StateFlow<Boolean> = _online

    @Volatile private var link: Link? = null
    @Volatile private var scanning = false

    init {
        try {
            val a = JSONArray(prefs.getString("tvs", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                saved[o.getString("mac")] = Tv(o.getString("id"), o.getString("name"), o.getString("host"), o.getInt("port"), o.getString("token"))
            }
        } catch (_: Exception) {}
    }

    private fun persist() {
        val a = JSONArray()
        synchronized(saved) {
            saved.forEach { (mac, t) ->
                a.put(JSONObject().put("mac", mac).put("id", t.id).put("name", t.name).put("host", t.host).put("port", t.port).put("token", t.token))
            }
        }
        prefs.edit().putString("tvs", a.toString()).apply()
    }

    private fun addressOf(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(6)
            .joinToString(":") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

    private fun entity(mac: String, tv: Tv) = DeviceEntity(name = tv.name, macAddress = mac, category = Device.Major.AUDIO_VIDEO)

    // ---- Local data ----

    fun localDeviceName(): String =
        Settings.Global.getString(context.contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "Phone"

    fun pairedDevices(): List<DeviceEntity> = synchronized(saved) { saved.map { entity(it.key, it.value) } }

    fun forget(address: String?): Boolean {
        address ?: return false
        val removed = synchronized(saved) { saved.remove(address) != null }
        if (removed) persist()
        return removed
    }

    // ---- Discovery ----

    fun startDiscovery(): Boolean {
        if (scanning) return true
        scanning = true
        Thread({
            val end = SystemClock.elapsedRealtime() + 12_000
            while (scanning && SystemClock.elapsedRealtime() < end) {
                for (tv in discover(900)) {
                    val mac = addressOf(tv.id)
                    found[mac] = tv
                    main.post { if (scannedDevices.none { it.macAddress == mac }) scannedDevices.add(entity(mac, tv)) }
                }
            }
            scanning = false
        }, "wifi-discovery").start()
        return true
    }

    fun cancelDiscovery(): Boolean { scanning = false; return true }

    private fun discover(ms: Int): List<Tv> {
        val out = LinkedHashMap<String, Tv>()
        try {
            DatagramSocket().use { ds ->
                ds.broadcast = true
                ds.soTimeout = 150
                val probe = "AIRTV?".toByteArray()
                val targets = LinkedHashSet<InetAddress>()
                targets.add(InetAddress.getByName("255.255.255.255"))
                try {
                    for (ni in NetworkInterface.getNetworkInterfaces()) {
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) ia.broadcast?.let { targets.add(it) }
                    }
                } catch (_: Exception) {}
                val end = SystemClock.elapsedRealtime() + ms
                var nextProbe = 0L
                val buf = ByteArray(512)
                while (SystemClock.elapsedRealtime() < end) {
                    if (SystemClock.elapsedRealtime() >= nextProbe) {
                        for (t in targets) try { ds.send(DatagramPacket(probe, probe.size, t, DISCOVERY_PORT)) } catch (_: Exception) {}
                        nextProbe = SystemClock.elapsedRealtime() + 300
                    }
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        ds.receive(p)
                        val f = String(p.data, 0, p.length).trim().split(' ')
                        if (f.size >= 4 && f[0] == "AIRTV!") {
                            val host = p.address.hostAddress ?: continue
                            out[f[1]] = Tv(f[1], unb64(f[2]), host, f[3].toIntOrNull() ?: PORT, "")
                        }
                    } catch (_: SocketTimeoutException) {}
                }
            }
        } catch (_: Exception) {}
        return out.values.toList()
    }

    // ---- "HID profile" ----

    fun start(autoConnectAddress: String) {
        _serviceRunning.value = true
        _registered.value = true
        // Go straight back to the TV used last time (or the one chosen for auto-connect).
        // "" = never set (use the paired TV), "-" = the user disconnected on purpose.
        val last = (prefs.getString("last", "") ?: "").ifEmpty { synchronized(saved) { saved.keys.firstOrNull() } ?: "" }
        when {
            isMacAddress(autoConnectAddress) -> connect(autoConnectAddress)
            isMacAddress(last) && synchronized(saved) { saved.containsKey(last) } -> connect(last)
        }
    }

    fun stop() {
        closeLink() // keeps the remembered TV, so the next start goes back to it
        _registered.value = false
        _serviceRunning.value = false
    }

    @Synchronized fun connect(address: String): Boolean {
        val mac = address.uppercase(Locale.US)
        val tv = synchronized(saved) { saved[mac] } ?: found[mac] ?: return false
        link?.close()
        _pairRequest.value = null
        _online.value = false
        // A TV that is already paired opens the remote at once; the link then comes up behind it
        // and keeps retrying, with the "connected" mark showing its real state.
        val known = tv.token.isNotEmpty()
        _state.value = DeviceHidConnectionState(if (known) BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_CONNECTING, tv.name)
        link = Link(mac, tv, known).also { it.start() }
        return true
    }

    /** The user chose to leave this TV: do not jump back to it by itself. */
    fun disconnect(): Boolean {
        prefs.edit().putString("last", "-").apply()
        return closeLink()
    }

    @Synchronized private fun closeLink(): Boolean {
        link?.close()
        link = null
        _online.value = false
        keys.post { release(0); release(1) }
        _pairRequest.value = null
        _state.value = DeviceHidConnectionState()
        return true
    }

    fun submitPairingCode(code: String) {
        _pairRequest.value = null
        link?.send("CODE ${code.filter { it.isDigit() }}")
    }

    private inner class Link(private val mac: String, private var tv: Tv, private val persistent: Boolean) : Thread("wifi-link") {
        @Volatile private var open = true
        @Volatile private var socket: Socket? = null
        private val queue = LinkedBlockingQueue<Pair<Long, String>>()

        fun send(cmd: String) { if (queue.size < 300) queue.offer(Pair(SystemClock.elapsedRealtime(), cmd)) }

        fun close() {
            open = false
            try { socket?.close() } catch (_: Exception) {}
            interrupt()
        }

        private fun giveUp() {
            synchronized(this@WifiRemoteCore) {
                if (link === this) {
                    link = null
                    _pairRequest.value = null
                    _online.value = false
                    _state.value = DeviceHidConnectionState()
                }
            }
        }

        override fun run() {
            var everConnected = false
            var failures = 0
            while (open) {
                val s = Socket()
                try {
                    s.connect(InetSocketAddress(tv.host, tv.port), 1500)
                } catch (e: Exception) {
                    try { s.close() } catch (_: Exception) {}
                    if (!open) return
                    failures++
                    // The TV may have a new address: look for it by its id.
                    if (failures % 2 == 0) discover(600).firstOrNull { it.id == tv.id }?.let { remember(tv.copy(host = it.host, port = it.port)) }
                    // Counted in attempts, not seconds, so a sleeping phone does not give up on wake.
                    // A paired TV is retried for as long as the remote is open; a new one gives up quickly.
                    if (!persistent && !everConnected && failures >= 4) { giveUp(); return }
                    try { sleep(minOf(300L * failures, 2500L)) } catch (_: InterruptedException) {}
                    continue
                }
                socket = s
                val authed = try { session(s) } catch (_: Exception) { false } finally { try { s.close() } catch (_: Exception) {} }
                socket = null
                if (link === this) _online.value = false
                if (!open) return
                if (authed) { everConnected = true; failures = 0 }
                else if (++failures >= 4 && !(persistent && tv.token.isNotEmpty())) { giveUp(); return }
                try { sleep(150) } catch (_: InterruptedException) {}
            }
        }

        private fun remember(t: Tv) {
            tv = t
            val known = synchronized(saved) { saved.containsKey(mac) }
            if (t.token.isNotEmpty() || known) { synchronized(saved) { saved[mac] = t }; persist() }
        }

        /** Runs one connection. Returns true if the TV accepted this phone. */
        private fun session(s: Socket): Boolean {
            s.tcpNoDelay = true
            s.soTimeout = 9000
            val out = s.getOutputStream()
            fun write(l: String) { synchronized(out) { out.write((l + "\n").toByteArray()); out.flush() } }
            write("HELLO ${b64(localDeviceName())} ${tv.token.ifEmpty { "-" }}")
            var authed = false
            val writer = Thread({
                try {
                    while (!s.isClosed) {
                        val item = queue.poll(3, TimeUnit.SECONDS)
                        if (item == null) { write("P"); continue }
                        val isCode = item.second.startsWith("CODE ")
                        if (!authed && !isCode) { // wait for the handshake; keep only fresh presses
                            if (SystemClock.elapsedRealtime() - item.first < 2500) { sleep(20); queue.offer(item) }
                            continue
                        }
                        if (authed && isCode) continue
                        if (!isCode && SystemClock.elapsedRealtime() - item.first > 2500) continue
                        write(item.second)
                    }
                } catch (_: Exception) {
                    try { s.close() } catch (_: Exception) {}
                }
            }, "wifi-link-writer")
            writer.start()
            try {
                val r = BufferedReader(InputStreamReader(s.getInputStream()))
                while (true) {
                    val l = r.readLine() ?: break
                    val p = l.split(' ')
                    when (p[0]) {
                        "OK" -> {
                            if (p.size >= 3) remember(tv.copy(id = p[1], name = unb64(p[2])))
                            authed = true
                            s.soTimeout = 9000
                            _pairRequest.value = null
                            if (open) { _online.value = true; prefs.edit().putString("last", mac).apply() }
                            val now = DeviceHidConnectionState(BluetoothProfile.STATE_CONNECTED, tv.name)
                            if (open && _state.value != now) _state.value = now
                        }
                        "PAIR" -> { s.soTimeout = 120_000; remember(tv.copy(token = "")); _pairRequest.value = PairRequest(tv.name, false) }
                        "NO" -> _pairRequest.value = PairRequest(tv.name, true)
                        "TOKEN" -> if (p.size >= 2) remember(tv.copy(token = p[1]))
                    }
                }
            } finally {
                writer.interrupt()
            }
            return authed
        }
    }

    // ---- Reports -> commands ----

    private fun send(cmd: String) { link?.send(cmd) }

    fun sendReport(id: Int, bytes: ByteArray): Boolean {
        if (link == null || _state.value.state != BluetoothProfile.STATE_CONNECTED) return false
        when (id) {
            REMOTE_REPORT_ID -> if (bytes.size >= 2) {
                val usage = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
                keys.post { if (usage == 0) release(0) else CONSUMER_KEYS[usage]?.let { press(0, it) } }
            }
            KEYBOARD_REPORT_ID -> if (bytes.size >= 2) {
                val mod = bytes[0].toInt() and 0xFF
                val usage = bytes[1].toInt() and 0xFF
                keys.post {
                    if (usage == 0) release(1)
                    else {
                        val key = KEYBOARD_KEYS[usage]
                        val shift = mod and 0x22 != 0
                        val ch = if (mod and 0x22.inv() == 0) printable(usage, shift) else null
                        when {
                            key != null -> press(1, key)
                            ch != null -> { release(1); sendText(ch.toString()) }
                        }
                    }
                }
            }
            MOUSE_REPORT_ID -> if (bytes.size >= 4) mouse(bytes[0].toInt(), bytes[1].toInt(), bytes[2].toInt(), bytes[3].toInt())
        }
        return true
    }

    fun sendText(text: String, enter: Boolean = false): Boolean {
        if (link == null || _state.value.state != BluetoothProfile.STATE_CONNECTED) return false
        if (text.isNotEmpty()) send("T " + Base64.encodeToString(text.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP))
        if (enter) send("K 66")
        return true
    }

    // Keys: the TV receiver takes whole presses, so holding a button is reproduced here.
    private val pending = arrayOfNulls<Runnable>(2)
    private val deferred = IntArray(2)
    private val longSent = BooleanArray(2)

    private fun press(slot: Int, code: Int) {
        release(slot)
        when {
            code == 23 || code == 66 -> { // OK: a short press on release, a long press when held
                deferred[slot] = code
                longSent[slot] = false
                val r = Runnable { longSent[slot] = true; send("H $code") }
                pending[slot] = r
                keys.postDelayed(r, 300)
            }
            code in REPEATING -> {
                send("K $code")
                val until = SystemClock.elapsedRealtime() + 15_000
                val r = object : Runnable {
                    override fun run() {
                        if (SystemClock.elapsedRealtime() > until) return
                        send("K $code")
                        keys.postDelayed(this, 100)
                    }
                }
                pending[slot] = r
                keys.postDelayed(r, 400)
            }
            else -> send("K $code")
        }
    }

    private fun release(slot: Int) {
        pending[slot]?.let { keys.removeCallbacks(it) }
        pending[slot] = null
        if (deferred[slot] != 0 && !longSent[slot]) send("K ${deferred[slot]}")
        deferred[slot] = 0
    }

    private var mouseButtons = 0

    @Synchronized private fun mouse(buttons: Int, dx: Int, dy: Int, wheel: Int) {
        if (dx != 0 || dy != 0) send("M %.1f %.1f".format(Locale.US, dx * POINTER_SCALE, dy * POINTER_SCALE))
        val changed = buttons xor mouseButtons
        if (changed and 1 != 0) send(if (buttons and 1 != 0) "TD" else "TU") // left: touch at the arrow
        if (changed and 2 != 0 && buttons and 2 != 0) send("K 4")          // right: Back, as Android does for a mouse
        if (changed and 4 != 0 && buttons and 4 != 0) send("K 3")          // middle: Home
        mouseButtons = buttons
        if (wheel != 0) send("S 0 $wheel")
    }

    private fun printable(usage: Int, shift: Boolean): Char? = when (usage) {
        in 0x04..0x1D -> ('a' + (usage - 0x04)).let { if (shift) it.uppercaseChar() else it }
        in 0x1E..0x27 -> (if (shift) "!@#$%^&*()" else "1234567890")[usage - 0x1E]
        in 0x2D..0x38 -> (if (shift) "_+{}||:\"~<>?" else "-=[]\\#;'`,./")[usage - 0x2D]
        else -> null
    }

    private companion object {
        const val PORT = 47830
        const val DISCOVERY_PORT = 47831
        const val POINTER_SCALE = 1.3f

        fun b64(s: String): String = Base64.encodeToString(s.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        fun unb64(s: String): String = try { String(Base64.decode(s, Base64.URL_SAFE)) } catch (_: Exception) { "TV" }

        /** HID consumer usage -> Android key code. */
        val CONSUMER_KEYS = mapOf(
            0x40 to 82, 0x41 to 23, 0x42 to 19, 0x43 to 20, 0x44 to 21, 0x45 to 22,
            0xCD to 85, 0xB0 to 126, 0xB1 to 127, 0xB7 to 86, 0xB6 to 88, 0xB5 to 87, 0xB4 to 89, 0xB3 to 90,
            0x61 to 175, 0xE9 to 24, 0xEA to 25, 0xE2 to 164, 0x6F to 221, 0x70 to 220, 0x9C to 166, 0x9D to 167,
            0x223 to 3, 0x224 to 4, 0x30 to 26, 0x69 to 183, 0x6A to 184, 0x6B to 186, 0x6C to 185
        )

        /** HID keyboard usage -> Android key code, for keys that are not characters. */
        val KEYBOARD_KEYS = mapOf(
            0x28 to 66, 0x29 to 111, 0x2A to 67, 0x2B to 61, 0x2C to 62, 0x46 to 120, 0x49 to 124, 0x4A to 122,
            0x4B to 92, 0x4C to 112, 0x4D to 123, 0x4E to 93, 0x4F to 22, 0x50 to 21, 0x51 to 20, 0x52 to 19
        ) + (0..11).associate { (0x3A + it) to (131 + it) }

        val REPEATING = setOf(19, 20, 21, 22, 24, 25, 67, 112, 62, 89, 90, 92, 93, 166, 167, 220, 221)
    }
}
