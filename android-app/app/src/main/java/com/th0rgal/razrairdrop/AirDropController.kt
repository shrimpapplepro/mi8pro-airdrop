package com.th0rgal.razrairdrop

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/** Inferred device category used to pick the right icon in the UI. */
enum class DeviceKind { PHONE, LAPTOP, TABLET, OTHER }

/** Infer [DeviceKind] from a human-readable device name or model string. */
fun inferDeviceKind(name: String): DeviceKind {
    val lower = name.lowercase()
    return when {
        lower.contains("iphone") || lower.contains("razr") || lower.contains("pixel") ||
            lower.contains("galaxy") || lower.contains("phone") -> DeviceKind.PHONE
        lower.contains("macbook") || lower.contains("imac") || lower.contains("mac") ||
            lower.contains("m2air") || lower.contains("laptop") -> DeviceKind.LAPTOP
        lower.contains("ipad") || lower.contains("tablet") -> DeviceKind.TABLET
        else -> DeviceKind.OTHER
    }
}

enum class ReceiveMode(val wire: String, val label: String) {
    OFF("off", "Off"),
    ASK("ask", "Ask"),
    AUTO("auto", "Auto-accept");

    companion object {
        fun fromWire(value: String?): ReceiveMode = when (value?.lowercase()) {
            "ask" -> ASK
            "auto" -> AUTO
            else -> OFF
        }
    }
}

data class AirDropPeer(
    val id: String,
    val name: String,
    val mac: String?,
    val rssi: Int?,
    val discoveredViaAirDrop: Boolean = false,
    val kind: DeviceKind = DeviceKind.OTHER,
) {
    /** Human name first; falls back to MAC then raw id — never leads with an address when a name is known. */
    val displayTitle: String
        get() = name.ifBlank { mac ?: id }

    /** Subtitle line: RSSI + MAC/status in a subtle secondary position. */
    val displaySubtitle: String
        get() = buildString {
            rssi?.let { append("${it} dBm") }
            mac?.let {
                if (isNotEmpty()) append("  ·  ")
                append(it)
            }
            if (isEmpty() && !discoveredViaAirDrop) append("AWDL only")
        }
}

/** What somebody wants to send us. */
data class IncomingRequest(
    val id: Int,
    val sender: String,
    val mac: String?,
    val items: List<String>,
    /** Not every sender says it. */
    val bytes: Long?,
) {
    /** "photo.jpg", or "photo.jpg and 2 more" */
    val summary: String
        get() = when (items.size) {
            0 -> "A file"
            1 -> items[0]
            else -> "${items[0]} and ${items.size - 1} more"
        }

    companion object {
        fun parse(json: JSONObject): IncomingRequest = IncomingRequest(
            id = json.optInt("id", -1),
            sender = json.optString("sender").trim(),
            mac = macFromLinkLocal(json.optString("address")),
            items = json.optJSONArray("items").strings(),
            bytes = json.optLong("bytes", 0).takeIf { it > 0 },
        )
    }
}

data class AirDropState(
    val moduleInstalled: Boolean = true,
    val rootAvailable: Boolean = true,
    val driverLoaded: Boolean = false,
    /** The phone is in AirDrop mode. */
    val radioRunning: Boolean = false,
    /** "80 MHz", or "20 MHz" when the fast way isn't available. */
    val link: String = "",
    val discoverable: Boolean = false,
    val mode: ReceiveMode = ReceiveMode.OFF,
    val preferredMode: ReceiveMode = ReceiveMode.ASK,
    val deviceName: String = "Mi 8 Pro",
    val downloadDir: String = "/sdcard/Download/AirDrop",
    val channel: Int = 149,
    val freq: Int = 5745,
    val autoStart: Boolean = false,
    val pending: IncomingRequest? = null,
    val lastError: String = "",
    /** Radio addresses only; see [PeerNames]. */
    val peers: List<AirDropPeer> = emptyList(),
)

/** How a transfer to another device is going. [Done] is the last one. */
sealed interface SendEvent {
    /** The device was found and its user is being asked. */
    data object Asking : SendEvent
    data object Accepted : SendEvent
    data class Progress(val bytes: Long, val total: Long) : SendEvent
    data class Done(val ok: Boolean, val message: String = "") : SendEvent
}

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else List(length()) { optString(it) }

/**
 * The radio address in an IPv6 link-local one, with or without brackets, scope and port
 * (e.g. [fe80::1c57:dcff:fee0:54d7%41]:8770 -> 1e:57:dc:e0:54:d7).
 */
internal fun macFromLinkLocal(address: String): String? = runCatching {
    val bare = address.removePrefix("[").substringBefore(']').substringBefore('%')
    if (!bare.startsWith("fe80::", ignoreCase = true)) return null
    val b = java.net.InetAddress.getByName(bare).address
    if (b.size != 16 || b[11] != 0xff.toByte() || b[12] != 0xfe.toByte()) return null
    listOf(b[8].toInt() xor 0x02, b[9].toInt(), b[10].toInt(), b[13].toInt(), b[14].toInt(), b[15].toInt())
        .joinToString(":") { "%02x".format(it and 0xff) }
}.getOrNull()

object AirDropController {
    private const val RUN_DIR = "/data/local/tmp/awdl"
    private const val CTL = "/data/adb/modules/razr-airdrop/bin/airdropctl"
    /** Devices that take AirDrop from us answer within a few seconds. */
    private const val SILENT_AFTER_MS = 5_000L

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Something in [readCachedState] is new. */
    val changes: SharedFlow<Unit> = _changes

    fun changed() {
        _changes.tryEmit(Unit)
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun ctl(arguments: String): String =
        "[ -x $CTL ] && exec $CTL $arguments; echo '{\"module_missing\":true}'; exit 127"

    private data class ExecOutput(val exitCode: Int, val stdout: String, val stderr: String)

    private suspend fun runCtl(arguments: String): ExecOutput = runRoot(ctl(arguments))

    /** Starts airdropctl with a command that ends when its input closes. */
    internal fun start(arguments: String): Process =
        ProcessBuilder("su", "-c", ctl("--attached $arguments")).redirectError(File("/dev/null")).start()

    /**
     * Each line that such a command prints. When nobody listens any more, its input closes,
     * and it stops and lets go of the radio.
     */
    private fun lines(arguments: String): Flow<String> = callbackFlow {
        val process = runCatching { start(arguments) }.getOrElse { close(); return@callbackFlow }
        thread(name = "airdropctl") {
            runCatching { process.inputStream.bufferedReader().forEachLine { trySendBlocking(it) } }
            close()
        }
        awaitClose { runCatching { process.outputStream.close() } }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private suspend fun runRoot(command: String): ExecOutput = withContext(Dispatchers.IO) {
        try {
            val proc = ProcessBuilder("su", "-c", command).start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            ExecOutput(code, stdout.trim(), stderr.trim())
        } catch (e: Exception) {
            ExecOutput(-1, "", e.message ?: "Failed to invoke su")
        }
    }

    /** The state as airdropctl last wrote it, without root and at once. */
    fun readCachedState(): AirDropState? {
        val file = File(RUN_DIR, "state.json")
        if (!file.canRead()) return null
        return runCatching { parseStateJson(file.readText()) }.getOrNull()
    }

    suspend fun getStatus(): AirDropState {
        val res = runCtl("status")
        return parseCommandState(res)
    }

    /** Checks the kernel, and enters AirDrop mode anew if the phone is in it. */
    suspend fun reloadDriver(): AirDropState = parseCommandState(runCtl("load"))

    suspend fun toggle(context: Context? = null): AirDropState {
        val res = runCtl("toggle")
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun setMode(mode: ReceiveMode, context: Context? = null): AirDropState {
        val res = runCtl("set-mode ${mode.wire}")
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun setConfig(
        deviceName: String,
        downloadDir: String,
        channel: Int,
        autoStart: Boolean,
        context: Context? = null,
    ): AirDropState {
        val cmd = buildString {
            append("set-config")
            append(" --name ").append(shellQuote(deviceName.trim().ifBlank { "Mi 8 Pro" }))
            append(" --dir ").append(shellQuote(downloadDir.trim().ifBlank { "/sdcard/Download/AirDrop" }))
            append(" --channel ").append(channel)
            append(" --auto-start ").append(if (autoStart) "1" else "0")
        }
        val res = runCtl(cmd)
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    /** The devices around: all of them again whenever that changes, for [seconds]. */
    fun search(context: Context, seconds: Int): Flow<List<AirDropPeer>> = channelFlow {
        val found = linkedMapOf<String, AirDropPeer>()
        var silent = emptyList<AirDropPeer>()
        suspend fun tell() = send(found.values + silent.filter { it.id !in found })

        val radios = launch {
            delay(SILENT_AFTER_MS)
            while (true) {
                silent = radioPeers(context)
                tell()
                delay(1_000)
            }
        }
        lines("browse $seconds").collect { line ->
            val event = runCatching { JSONObject(line) }.getOrNull() ?: return@collect
            if (event.optString("event") != "receiver") return@collect
            val mac = macFromLinkLocal(event.optString("address"))
            val name = event.optString("name").trim()
            val id = mac ?: event.optString("id")
            PeerNames.put(context, mac, name)
            found[id] = AirDropPeer(id, name, mac, rssi = null, discoveredViaAirDrop = true, kind = inferDeviceKind(name))
            tell()
        }
        radios.cancel()
    }.distinctUntilChanged()

    /** Everything on the radio, whether it takes AirDrop from us or not. */
    private suspend fun radioPeers(context: Context): List<AirDropPeer> = withContext(Dispatchers.IO) {
        runCatching { File(RUN_DIR, "peers.txt").readLines() }.getOrDefault(emptyList())
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .map { mac -> radioPeer(mac, PeerNames.get(context, mac)) }
    }

    private fun radioPeer(mac: String, name: String) =
        AirDropPeer(id = mac, name = name, mac = mac, rssi = null, kind = inferDeviceKind(name))

    /** Sends files or a link. */
    fun send(peer: AirDropPeer, files: List<String>, url: String?): Flow<SendEvent> = flow {
        val to = if (peer.mac.isNullOrBlank()) "--to ${shellQuote(peer.id)}" else "--mac ${shellQuote(peer.mac)}"
        val what = if (url != null) "--url ${shellQuote(url)}" else "-- " + files.joinToString(" ") { shellQuote(it) }
        var done = false
        lines("send $to $what").collect { line ->
            val event = runCatching { JSONObject(line) }.getOrNull() ?: return@collect
            when (event.optString("event")) {
                "receiver" -> emit(SendEvent.Asking)
                "accepted" -> emit(SendEvent.Accepted)
                "progress" -> emit(SendEvent.Progress(event.optLong("bytes"), event.optLong("total")))
                "delivered" -> { done = true; emit(SendEvent.Done(true)) }
                "declined" -> {
                    done = true
                    emit(SendEvent.Done(false, if (event.optBoolean("unanswered")) "Nobody answered." else "They declined."))
                }
                "failed" -> { done = true; emit(SendEvent.Done(false, friendlySendError(event.optString("reason")))) }
            }
        }
        if (!done) emit(SendEvent.Done(false, "AirDrop stopped unexpectedly. Try again."))
    }

    /** Answers a request, and has the pill follow. */
    suspend fun answer(context: Context, id: Int, accept: Boolean): Boolean {
        val island = AirDropIslandOverlay.get(context)
        if (accept) island.accepted(id) else island.hideRequest(id)
        val ok = runCtl("${if (accept) "accept" else "decline"} $id").exitCode == 0
        if (!ok) island.hideRequest(id)
        changed()
        requestTileSync(context)
        return ok
    }

    /** Adds a received link to the list next to the files. */
    suspend fun saveLink(sender: String, url: String) {
        runCtl("save-link ${shellQuote(sender)} ${shellQuote(url)}")
    }

    suspend fun readLogs(): String {
        val res = runCtl("logs")
        return res.stdout.ifBlank { res.stderr.ifBlank { "No logs yet." } }
    }

    fun requestTileSync(context: Context) {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, AirDropTileService::class.java),
            )
        }
    }

    /** Turn owly's last error line into something a person can act on. */
    fun friendlySendError(raw: String): String {
        val r = raw.lowercase()
        return when {
            "doesn't list us" in r || "does not list us" in r ->
                "It only accepts AirDrop from its contacts. Ask them to set AirDrop to Everyone for 10 minutes, then try again."
            "timed out" in r || "open its port" in r || "no receiver" in r || "looking for" in r ->
                "Couldn't reach it. Make sure it's awake with AirDrop on, then try again."
            else -> raw.lines().lastOrNull { it.isNotBlank() }?.take(140) ?: "Transfer failed"
        }
    }

    /** What `airdropctl hold` says first: the state. */
    internal fun parseHoldState(started: Boolean, line: String?): AirDropState = parseCommandState(
        when {
            !started || line == null -> ExecOutput(-1, "", "")
            else -> ExecOutput(0, line, "")
        }
    )

    private fun parseCommandState(res: ExecOutput): AirDropState {
        if (res.exitCode == -1) {
            return (readCachedState() ?: AirDropState()).copy(
                rootAvailable = false,
                lastError = "Root access (su) required. Grant root in Magisk / KernelSU.",
            )
        }
        if (res.exitCode == 127 || res.stdout.contains("\"module_missing\":true")) {
            return AirDropState(
                moduleInstalled = false,
                rootAvailable = true,
                lastError = "Flash razr-airdrop-magisk zip in Magisk / KernelSU and reboot.",
            )
        }
        val jsonLine = extractJsonLine(res.stdout)
        if (jsonLine != null) {
            return runCatching { parseStateJson(jsonLine) }.getOrElse {
                AirDropState(lastError = "Malformed status JSON: ${it.message}")
            }
        }
        return (readCachedState() ?: AirDropState()).copy(
            lastError = res.stderr.ifBlank { res.stdout.ifBlank { "Command failed (exit ${res.exitCode})" } },
        )
    }

    private fun extractJsonLine(text: String): String? =
        text.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") && it.endsWith("}") }

    private fun parseStateJson(raw: String): AirDropState {
        val obj = JSONObject(raw)
        val peers = obj.optJSONArray("peers") ?: JSONArray()
        return AirDropState(
            driverLoaded = obj.optBoolean("driver_loaded"),
            radioRunning = obj.optBoolean("standalone_running"),
            link = obj.optString("link"),
            discoverable = obj.optBoolean("discoverable"),
            mode = ReceiveMode.fromWire(obj.optString("mode")),
            preferredMode = ReceiveMode.fromWire(obj.optString("preferred_mode", "ask")),
            deviceName = obj.optString("device_name", "Mi 8 Pro"),
            downloadDir = obj.optString("download_dir", "/sdcard/Download/AirDrop"),
            channel = obj.optInt("channel", 149),
            freq = obj.optInt("freq", 5745),
            autoStart = obj.optBoolean("auto_start"),
            pending = obj.optJSONObject("pending")?.let(IncomingRequest::parse),
            lastError = obj.optString("last_error"),
            peers = List(peers.length()) { peers.getJSONObject(it).getString("mac").lowercase() }
                .map { radioPeer(it, "") },
        )
    }
}
