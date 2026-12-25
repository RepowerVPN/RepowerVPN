package io.repower.vpn
import kotlinx.coroutines.CoroutineScope

import android.app.Application
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.repower.DeltaUpdateManager
import io.repower.vpn.core.Argo
import io.repower.vpn.core.BuiltinSubs
import io.repower.vpn.core.ConfigDoctor
import io.repower.vpn.core.Engine
import io.repower.vpn.core.Fenix
import io.repower.vpn.core.LinkParser
import io.repower.vpn.core.LocalBridge
import io.repower.vpn.core.NetworkMemory
import io.repower.vpn.core.GreenTunnel
import io.repower.vpn.core.Notifier
import io.repower.vpn.core.ByteArrayHttpConnection
import io.repower.vpn.core.Protocols
import io.repower.vpn.core.ProxyClient
import io.repower.vpn.core.ProxySpec
import io.repower.vpn.core.ServerConfig
import io.repower.vpn.core.Smart
import io.repower.vpn.core.Store
import io.repower.vpn.core.Str
import io.repower.vpn.core.TrustCenter
import io.repower.vpn.core.VpnEngine
import io.repower.vpn.core.VpnState
import io.repower.vpn.core.Warp
import io.repower.vpn.core.WarpIdentity
import io.repower.vpn.core.XrayConfig
import io.repower.vpn.core.XrayOptions
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * One message of the one-way channel feed.
 * repower-fixes-v9: carries only the media of the post itself (photo / document).
 * The avatar of a tagged channel and link previews are never parsed, so a
 * tagged @channel can never make its own picture appear inside a message.
 */
data class ChannelMsg(
    val id: String,
    val text: String,
    val date: String,
    val photo: String = "",
    val docUrl: String = "",
    val docName: String = "",
    val docSize: String = "",
)

/** repower-fixes-v9: live state of a messenger file download (percent + cancel). */
data class FileDl(
    val name: String,
    val total: Long,
    val done: Long,
    val status: Int, // 1 downloading, 2 done, 3 failed
    val error: String = "",
) {
    val percent: Int get() = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
}

/** State of one protocol core update (statusKey is a Strings.kt key). */
data class CoreState(val statusKey: String, val version: Int = 0)

/** Live state of the in-app APK updater (delta or full fallback + Android installer). */
data class UpdateState(
    val status: String = "idle",
    val versionName: String = "",
    val progress: Int = 0,
    val mode: String = "",
    val downloadSize: Long = 0L,
    val fullSize: Long = 0L,
    val notes: String = "",
)

// repower-fixes-v8: file scope, so they are ready before AppViewModel.init runs
private val entityRe = Regex("&(#x?)?([0-9a-fA-F]{1,7});?")
private val leftoverRe = Regex("&[a-zA-Z#][a-zA-Z0-9#]{0,9};")

/** Progress of the Smart Connect run. */
data class SmartState(
    val running: Boolean = false,
    /** 0 idle, 1 internet, 2 censorship, 3 quality, 4 picking, 5 done */
    val step: Int = 0,
    val report: Smart.Report? = null,
    val picked: String? = null,
    val failed: Boolean = false,
)

/** State of the Config Doctor screen. */
data class DoctorState(
    val target: ServerConfig? = null,
    val report: ConfigDoctor.Report? = null,
    val running: Boolean = false,
    val deep: Boolean = true,
    val fixResults: Map<String, ConfigDoctor.FixResult> = emptyMap(),
    val testing: String = "",
    val message: String = "",
)

/** State of the Trust Center screen. */
data class TrustState(
    val report: TrustCenter.Report? = null,
    val running: Boolean = false,
    /** Check id whose remediation action (connect/re-test) is currently running. */
    val fixing: String = "",
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val liveJobs = java.util.Collections.synchronizedList(mutableListOf<Job>())

    companion object {
        const val APP_VERSION = "1.9.0"
        const val RELEASES_URL = "https://github.com/RepowerVPN/RepowerVPN/releases"
        const val BRIDGE_STATE = "fenix-bridge"
        const val CHANNEL_URL = "https://t.me/s/repowervpn"
        const val FENIX_WINDOW_MS = 180_000L
        /** Fast health test for subscription servers: TCP and xray, 2 s each. */
        const val HEALTH_TIMEOUT_MS = 2_000
        /** Free configs slower than this never reach the server list. */
        const val FREE_MAX_PING_MS = 500L
        private const val HEALTH_PARALLEL = 8
        private const val CHANNEL_CACHE = "channel_cache"
        private const val SAVED_KEY = "saved_msgs"
        private const val PINNED_KEY = "pinned_msgs"
        private const val CORE_BASE =
            "https://raw.githubusercontent.com/smartlmgpt-create/RepowerVPN/main/updates"
        private val CORE_PROTOS = listOf("vless", "vmess", "trojan", "shadowsocks")
        private const val MODE_DIRECT = 0
        private const val MODE_HTTP_PROXY = 1
        private const val MODE_SOCKS = 2
        private const val MODE_USER_PROXY = 3
        private const val MODE_PSIPHON = 4
        /** Public proxy lists - several mirrors so one blocked host cannot stop the fetch. */
        private val FREE_SOCKS_URLS = listOf(
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
            "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/socks5.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
            "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt",
            "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/socks5.txt",
        )
        private val FREE_HTTP_URLS = listOf(
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
            "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
            "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/http.txt",
            "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt",
        )
        private const val RELEASES_API =
            "https://api.github.com/repos/RepowerVPN/RepowerVPN/releases/latest"
    }

    private val store = Store(app)
    private val ctx: Context get() = getApplication<Application>().applicationContext

    var sharedHandled by mutableStateOf(false)
        private set

    // ------------------------------------------------------------------ state
    private val _state = MutableStateFlow(VpnState.DISCONNECTED)
    val state: StateFlow<VpnState> = _state

    private val _rawState = MutableStateFlow("disconnected")
    val rawState: StateFlow<String> = _rawState

    /** last engine error (from VpnSvc "error:…"), empty when fine */
    private val _error = MutableStateFlow("")
    val error: StateFlow<String> = _error

    private val _nativeLog = MutableStateFlow("")
    val nativeLog: StateFlow<String> = _nativeLog

    private val _servers = MutableStateFlow<List<ServerConfig>>(emptyList())
    val servers: StateFlow<List<ServerConfig>> = _servers

    private val _current = MutableStateFlow<ServerConfig?>(null)
    val current: StateFlow<ServerConfig?> = _current

    private val _subs = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val subs: StateFlow<List<Pair<String, String>>> = _subs

    private val _pings = MutableStateFlow<Map<String, Long>>(emptyMap())
    val pings: StateFlow<Map<String, Long>> = _pings

    private val _traffic = MutableStateFlow(0L to 0L)
    val traffic: StateFlow<Pair<Long, Long>> = _traffic

    /** Current download/upload rate in bytes per second. */
    private val _speed = MutableStateFlow(0L to 0L)
    val speed: StateFlow<Pair<Long, Long>> = _speed

    /** "CC|Country name" of the exit server, empty while unknown or disconnected. */
    private val _exitCountry = MutableStateFlow("")
    val exitCountry: StateFlow<String> = _exitCountry

    private val _opts = MutableStateFlow(XrayOptions())
    val opts: StateFlow<XrayOptions> = _opts

    private val _argo = MutableStateFlow(Argo.Cfg())
    val argo: StateFlow<Argo.Cfg> = _argo

    private val _fenixSignedIn = MutableStateFlow(false)
    val fenixSignedIn: StateFlow<Boolean> = _fenixSignedIn

    private val _fenixStatus = MutableStateFlow("")
    val fenixStatus: StateFlow<String> = _fenixStatus

    private val _warpIdentity = MutableStateFlow<WarpIdentity?>(null)
    val warpIdentity: StateFlow<WarpIdentity?> = _warpIdentity

    private val _bypass = MutableStateFlow<Set<String>>(emptySet())
    val bypass: StateFlow<Set<String>> = _bypass

    private val _autoReconnect = MutableStateFlow(true)
    @Volatile private var userWantsVpn = false
    @Volatile private var startedBySmart = false
    private var netWatcher: io.repower.vpn.core.NetworkWatcher? = null
    private var lastSavedGoodKey: String = ""
    val autoReconnect: StateFlow<Boolean> = _autoReconnect

    /** User supplied proxy used to reach Telegram for the messenger feed. */
    data class TgProxy(
        val type: String = "socks",
        val host: String = "",
        val port: Int = 0,
        val user: String = "",
        val pass: String = "",
        val secret: String = "",
    )

    private val _tgProxyOn = MutableStateFlow(false)
    val tgProxyOn: StateFlow<Boolean> = _tgProxyOn
    private val _tgProxy = MutableStateFlow(TgProxy())
    val tgProxy: StateFlow<TgProxy> = _tgProxy

    private fun userProxy(): TgProxy? {
        if (!_tgProxyOn.value) return null
        val p = _tgProxy.value
        // MTProto cannot be used as a plain java.net proxy - it is only kept/exported
        if (p.type.equals("mtproto", true)) return null
        return if (p.host.isNotBlank() && p.port > 0) p else null
    }

    // ------------------------------------------------------- event log
    /** One line of the in-app log: what the app did, in plain words. */
    data class AppEvent(val time: String, val tag: String, val text: String)

    private val _events = MutableStateFlow<List<AppEvent>>(emptyList())
    val events: StateFlow<List<AppEvent>> = _events

    /**
     * Adds a line to the in-app log. It shows which way the traffic actually went
     * (proxy, tunnel, direct) - that is the fastest way to see whether the
     * messenger proxy really carries the traffic.
     */
    fun logEvent(tag: String, text: String) {
        // Always format with Latin digits first; localizeDigits adds Persian digits only for fa.
        val rawTime = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        val time = Str.localizeDigits(rawTime)
        _events.value = (listOf(AppEvent(time, tag, text)) + _events.value).take(300)
    }

    fun clearEvents() { _events.value = emptyList() }

    // ------------------------------------------------------- free proxies
    /** A proxy address from the public lists. */
    data class FreeProxy(
        val host: String,
        val port: Int,
        val type: String = "socks",
        val latency: Long = -1,
        val user: String = "",
        val pass: String = "",
    )

    private val _freeProxies = MutableStateFlow<List<FreeProxy>>(emptyList())
    val freeProxies: StateFlow<List<FreeProxy>> = _freeProxies

    private val _freeProxyStatus = MutableStateFlow("")
    val freeProxyStatus: StateFlow<String> = _freeProxyStatus

    private var freeProxyJob: Job? = null

    /**
     * Downloads several public proxy lists, tests every address for real end-to-end
     * Telegram access (not only a TCP connect, which many dead proxies pass) and
     * keeps the working ones ordered by latency.
     */
    fun fetchFreeProxies() {
        if (freeProxyJob?.isActive == true) return
        _freeProxyStatus.value = Str["proxy_free_fetching"]
        freeProxyJob = trackJob {
            val sources = FREE_SOCKS_URLS.map { "socks" to it } + FREE_HTTP_URLS.map { "http" to it }
            val fetched = coroutineScope {
                sources.map { (type, url) ->
                    async(Dispatchers.IO) {
                        val body = withTimeoutOrNull(14_000) {
                            runCatching { fetchViaTransports(listOf(url), 7_000) }.getOrNull()
                        }
                        if (body.isNullOrBlank()) null else type to body
                    }
                }.awaitAll().filterNotNull()
            }
            val list = ArrayList<FreeProxy>()
            fetched.forEach { (type, body) -> list += parseProxyList(body, type) }
            val candidates = list.distinctBy { "${it.type}-${it.host}:${it.port}" }.take(120)
            if (candidates.isEmpty()) {
                withContext(Dispatchers.Main) { _freeProxyStatus.value = Str["proxy_free_none"] }
                return@trackJob
            }
            val gate = Semaphore(32)
            val checked = coroutineScope {
                candidates.map { p ->
                    async(Dispatchers.IO) { gate.withPermit { checkProxy(p) } }
                }.awaitAll()
            }
            val good = checked.filter { it.latency >= 0 }.sortedBy { it.latency }.take(40)
            withContext(Dispatchers.Main) {
                _freeProxies.value = good
                _freeProxyStatus.value =
                    if (good.isEmpty()) Str["proxy_free_none"] else Str["proxy_free_found"]
                logEvent("proxy", "free list - ${good.size} of ${candidates.size} work with Telegram")
            }
        }
    }

    /** A proxy address becomes the messenger proxy of the app. */
    fun applyFreeProxy(p: FreeProxy) {
        setTgProxy(TgProxy(type = p.type, host = p.host, port = p.port, user = p.user, pass = p.pass))
        setTgProxyOn(true)
        _freeProxyStatus.value = "${Str["proxy_free_applied"]}  ${p.host}:${p.port}"
        logEvent("proxy", "selected ${p.type} ${p.host}:${p.port}")
        say(Str["proxy_free_applied"])
        // immediately refresh the feed through the newly selected proxy
        fetchChannel()
    }

    /** "ip:port", "type://[user:pass@]ip:port" and "user:pass@ip:port" per line. */
    private fun parseProxyList(body: String, type: String): List<FreeProxy> {
        val out = LinkedHashMap<String, FreeProxy>()
        body.lineSequence().forEach { raw ->
            var line = raw.trim().trim('"', ',', ';')
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("{")) return@forEach
            var kind = type
            val schemeAt = line.indexOf("://")
            if (schemeAt > 0) {
                val scheme = line.substring(0, schemeAt).lowercase()
                kind = when {
                    scheme.startsWith("socks") -> "socks"
                    scheme.startsWith("http") -> "http"
                    else -> return@forEach
                }
                line = line.substring(schemeAt + 3)
            }
            line = line.substringBefore('/').substringBefore('?').substringBefore('#').trim()
            var user = ""
            var pass = ""
            if (line.contains('@')) {
                val cred = line.substringBeforeLast('@')
                line = line.substringAfterLast('@')
                if (cred.contains(':')) {
                    user = cred.substringBefore(':')
                    pass = cred.substringAfter(':')
                } else {
                    user = cred
                }
            }
            val host = line.substringBefore(':').trim()
            val port = line.substringAfter(':', "").substringBefore(':').trim().toIntOrNull()
                ?: return@forEach
            if (host.isEmpty() || host.length > 253 || !host.matches(Regex("[A-Za-z0-9._-]+"))) return@forEach
            if (port !in 1..65535) return@forEach
            out["$kind:$host:$port"] = FreeProxy(host, port, kind, user = user, pass = pass)
        }
        return out.values.toList()
    }

    /** Tries the given urls until one of them answers. */
    private suspend fun fetchText(urls: List<String>): String = fetchViaTransports(urls, 8_000)

    /** A proxy is usable only when a real Telegram request succeeds through it. */
    private fun checkProxy(p: FreeProxy): FreeProxy {
        val started = System.currentTimeMillis()
        val tcpOk = runCatching {
            val s = java.net.Socket()
            s.connect(java.net.InetSocketAddress(p.host, p.port), 1600)
            s.close()
            true
        }.getOrDefault(false)
        if (!tcpOk) return p.copy(latency = -1)
        val spec = ProxySpec(p.type, p.host, p.port, p.user, p.pass, timeoutMs = 7_000)
        val ok = try {
            val body = ProxyClient.get(spec, CHANNEL_URL, 7_000)
            body.length > 500 && (body.contains("tgme_widget_message") || body.contains("tgme_channel_info"))
        } catch (e: Throwable) {
            false
        } finally {
            if (p.type != "http") runCatching { ProxyClient.release(spec) }
        }
        return if (ok) p.copy(latency = (System.currentTimeMillis() - started).coerceAtLeast(1)) else p.copy(latency = -1)
    }

    /** The messenger proxy as a [ProxySpec] for the SOCKS/HTTP client. */
    private fun userSpec(p: TgProxy): ProxySpec = ProxySpec(
        type = p.type,
        host = p.host,
        port = p.port,
        user = p.user,
        pass = p.pass,
    )

    private fun installProxyAuth() {
        runCatching {
            java.net.Authenticator.setDefault(object : java.net.Authenticator() {
                override fun getPasswordAuthentication(): java.net.PasswordAuthentication? {
                    val p = userProxy() ?: return null
                    if (p.user.isBlank()) return null
                    return java.net.PasswordAuthentication(p.user, p.pass.toCharArray())
                }
            })
        }
    }

    fun setTgProxyOn(on: Boolean) {
        _tgProxyOn.value = on
        store.putBool("tg_proxy_on", on)
        installProxyAuth()
    }

    fun setTgProxy(p: TgProxy) {
        _tgProxy.value = p
        store.putString("tg_proxy_type", p.type)
        store.putString("tg_proxy_host", p.host)
        store.putInt("tg_proxy_port", p.port)
        store.putString("tg_proxy_user", p.user)
        store.putString("tg_proxy_pass", p.pass)
        store.putString("tg_proxy_secret", p.secret)
        installProxyAuth()
    }

    // ------------------------------------------------- telegram proxy backup
    /**
     * The proxy as a Telegram proxy link:
     *   tg://proxy?server=host&port=443&user=me&pass=secret
     * Telegram, v2rayNG and this app all understand this form.
     */
    fun tgProxyLink(): String {
        val p = _tgProxy.value
        val sb = StringBuilder("tg://proxy?server=")
        sb.append(Uri.encode(p.host))
        sb.append("&port=").append(p.port)
        if (p.user.isNotBlank()) {
            sb.append("&user=").append(Uri.encode(p.user))
            sb.append("&pass=").append(Uri.encode(p.pass))
        }
        if (p.secret.isNotBlank()) sb.append("&secret=").append(Uri.encode(p.secret))
        return sb.toString()
    }

    /** Copies any text to the clipboard (used by the proxy backup). */
    fun copyToClipboard(text: String): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("repower", text))
        true
    }.getOrDefault(false)

    /** Proxy backup: writes the proxy link to the clipboard. */
    fun exportTgProxyToClipboard(): Boolean {
        val p = _tgProxy.value
        if (p.host.isBlank() || p.port <= 0) {
            say(Str["proxy_invalid"])
            return false
        }
        val ok = copyToClipboard(tgProxyLink())
        say(if (ok) Str["proxy_copied"] else Str["proxy_invalid"])
        return ok
    }

    /** Proxy restore: reads a proxy link from the clipboard and applies it. */
    fun importTgProxyFromClipboard(): Boolean {
        val text = clipboardText()
        if (!importTgProxyText(text)) {
            say(Str["proxy_invalid"])
            return false
        }
        return true
    }

    /** Applies a proxy link (tg://proxy, socks5://, socks://, http://, https://). */
    fun importTgProxyText(text: String): Boolean {
        val parsed = parseProxyLink(text.trim()) ?: return false
        setTgProxy(parsed)
        setTgProxyOn(true)
        say(Str["proxy_imported"])
        return true
    }

    /** Parses a proxy link into [TgProxy]; null when the link is not usable. */
    private fun parseProxyLink(raw: String): TgProxy? {
        val t = raw.trim()
        if (t.isBlank()) return null
        if (t.startsWith("tg://", ignoreCase = true)) {
            val q = t.substringAfter('?', "")
            val params = HashMap<String, String>()
            q.split('&').forEach { kv ->
                if (kv.isEmpty()) return@forEach
                val i = kv.indexOf('=')
                if (i <= 0) return@forEach
                params[kv.substring(0, i).lowercase()] = Uri.decode(kv.substring(i + 1))
            }
            val host = params["server"]?.trim().orEmpty()
            val port = params["port"]?.trim()?.toIntOrNull() ?: 0
            if (host.isBlank() || port !in 1..65535) return null
            val secret = params["secret"].orEmpty()
            return TgProxy(
                // A tg://proxy link with a secret but no explicit type is an MTProto proxy.
                type = params["type"]?.takeIf { it.isNotBlank() }
                    ?: if (secret.isNotBlank()) "mtproto" else "socks",
                host = host,
                port = port,
                user = params["user"].orEmpty(),
                pass = params["pass"].orEmpty(),
                secret = secret,
            )
        }
        val m = Regex("^(socks5|socks|http|https)://(.*)$", RegexOption.IGNORE_CASE).find(t) ?: return null
        val scheme = m.groupValues[1].lowercase()
        val rest = m.groupValues[2]
        val hostPart = rest.substringAfterLast('@')
        val cred = rest.substringBeforeLast('@', "")
        val host = hostPart.substringBefore(':').trim()
        val port = hostPart.substringAfter(':', "").trim().toIntOrNull() ?: 0
        if (host.isBlank() || port !in 1..65535) return null
        val user = cred.substringBefore(':', "")
        val pass = cred.substringAfter(':', "")
        return TgProxy(
            type = if (scheme.startsWith("socks")) "socks" else "http",
            host = host,
            port = port,
            user = user,
            pass = pass,
        )
    }

    /** Result of the last Telegram proxy test (empty when it never ran). */
    private val _tgProxyTest = MutableStateFlow("")
    val tgProxyTest: StateFlow<String> = _tgProxyTest

    /**
     * Checks that the configured proxy really carries the traffic: the exit IP of
     * the proxy is read through it, so a broken proxy cannot look like a working one.
     */
    fun testTgProxy() {
        val p = userProxy()
        if (p == null) {
            _tgProxyTest.value = Str["tg_proxy_test_no"]
            return
        }
        _tgProxyTest.value = Str["tg_proxy_testing"]
        trackJob {
            val res = runCatching {
                val body = ProxyClient.get(userSpec(p), "https://api.ipify.org?format=json", 15000)
                val ip = runCatching { org.json.JSONObject(body).optString("ip", "") }.getOrDefault("")
                ip
            }
            withContext(Dispatchers.Main) {
                _tgProxyTest.value = res.fold(
                    onSuccess = { ip ->
                        logEvent("proxy", "test ok · exit IP " + ip.ifBlank { "?" })
                        if (ip.isBlank()) Str["tg_proxy_ok"] else "${Str["tg_proxy_ok"]}  $ip"
                    },
                    onFailure = {
                        logEvent("proxy", "test failed · " + (it.message ?: it.javaClass.simpleName))
                        Str["tg_proxy_fail"]
                    },
                )
            }
        }
    }

    /** Telegram's "Share" button: copies the proxy link and opens the share sheet. */
    fun shareTgProxy() {
        val p = _tgProxy.value
        if (p.host.isBlank() || p.port <= 0) {
            say(Str["proxy_invalid"])
            return
        }
        val link = tgProxyLink()
        copyToClipboard(link)
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, link)
            }
            ctx.startActivity(
                Intent.createChooser(send, Str["proxy_share"])
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { say(Str["proxy_copied"]) }
    }

    /**
     * Adds the current Telegram proxy to the server list (as a socks/http config),
     * so it shows up under its own protocol category next to the other servers.
     */
    fun addTgProxyAsServer(): Boolean {
        val p = _tgProxy.value
        if (p.host.isBlank() || p.port <= 0) {
            say(Str["proxy_invalid"])
            return false
        }
        val cfg = ServerConfig(
            id = "proxy_${System.nanoTime()}",
            proto = if (p.type.equals("http", true)) Protocols.HTTP else Protocols.SOCKS,
            name = "${Str.protoName(if (p.type.equals("http", true)) Protocols.HTTP else Protocols.SOCKS)} ${p.host}",
            host = p.host,
            port = p.port,
            user = p.user.ifBlank { null },
            pass = p.pass.ifBlank { null },
            src = "proxy",
            manual = true,
        )
        addServer(cfg)
        say(Str["proxy_added_server"])
        return true
    }
    private val _navAnim = MutableStateFlow(true)
    val navAnim: StateFlow<Boolean> = _navAnim
    private val _lang = MutableStateFlow("fa")
    private val _themeMode = MutableStateFlow("auto")
    val themeMode: StateFlow<String> = _themeMode
    val lang: StateFlow<String> = _lang

    private val _smart = MutableStateFlow(SmartState())
    val smart: StateFlow<SmartState> = _smart

    /** Running Smart Connect job, so picking a protocol by hand really stops it. */
    private var smartJob: Job? = null

    private val _channel = MutableStateFlow<List<ChannelMsg>>(emptyList())
    val channel: StateFlow<List<ChannelMsg>> = _channel

    private val _channelLoading = MutableStateFlow(false)
    val channelLoading: StateFlow<Boolean> = _channelLoading

    private val _channelCached = MutableStateFlow(false)
    val channelCached: StateFlow<Boolean> = _channelCached

    private val _saved = MutableStateFlow<List<ChannelMsg>>(emptyList())
    val saved: StateFlow<List<ChannelMsg>> = _saved

    private val _pinned = MutableStateFlow<Set<String>>(emptySet())
    val pinned: StateFlow<Set<String>> = _pinned

    private val _firstRun = MutableStateFlow(false)
    val firstRun: StateFlow<Boolean> = _firstRun

    private val _activeLabel = MutableStateFlow("")
    val activeLabel: StateFlow<String> = _activeLabel

    /** Protocol that was connected by hand (warp / psiphon / fenix / argo / a config). */
    private val _activeProto = MutableStateFlow("")
    val activeProto: StateFlow<String> = _activeProto

    private val _core = MutableStateFlow<Map<String, CoreState>>(emptyMap())
    val core: StateFlow<Map<String, CoreState>> = _core

    private val _toast = MutableStateFlow("")
    val toast: StateFlow<String> = _toast

    private val _updateInfo = MutableStateFlow("")
    val updateInfo: StateFlow<String> = _updateInfo

    private val _updateUrl = MutableStateFlow(RELEASES_URL)
    val updateUrl: StateFlow<String> = _updateUrl

    private val _updateState = MutableStateFlow(UpdateState())
    val updateState: StateFlow<UpdateState> = _updateState

    /** Receives every event from the native updater (background or receiver thread). */
    private val updateListener = object : DeltaUpdateManager.Listener {
        override fun onUpdateStatus(status: String, version: String, progress: Int) {
            val prev = _updateState.value
            _updateState.value = prev.copy(
                status = status,
                versionName = version.ifBlank { prev.versionName },
                progress = progress.coerceIn(0, 100),
            )
            if (status == "checking") _updateInfo.value = Str["update_checking"]
            else if (status == "up_to_date") _updateInfo.value = Str["update_latest"]
            else if (status == "available") {
                _updateInfo.value = if (version.isBlank()) Str["update_new"] else "${Str["update_new"]} $version"
            }
        }

        override fun onUpdateAvailable(infoJson: String) {
            runCatching {
                val o = JSONObject(infoJson)
                val prev = _updateState.value
                _updateState.value = prev.copy(
                    status = "available",
                    versionName = o.optString("versionName", prev.versionName),
                    mode = o.optString("mode", "full"),
                    downloadSize = o.optLong("downloadSize", 0L),
                    fullSize = o.optLong("fullSize", 0L),
                    notes = o.optString("notes", ""),
                    progress = 0,
                )
            }
        }
    }

    private val _warpEp = MutableStateFlow(0)
    val warpEp: StateFlow<Int> = _warpEp

    /** Result of the WARP connection test. */
    data class WarpTest(
        val running: Boolean = false,
        val ok: Boolean = false,
        val ms: Long = -1,
        val viaTunnel: Boolean = false,
    )

    private val _warpTest = MutableStateFlow(WarpTest())
    val warpTest: StateFlow<WarpTest> = _warpTest

    // ---- 1.9 Self-Driving VPN: Network Memory / Config Doctor / Trust Center
    private val _memoryProfiles = MutableStateFlow<List<NetworkMemory.Profile>>(emptyList())
    val memoryProfiles: StateFlow<List<NetworkMemory.Profile>> = _memoryProfiles
    private val _memoryCurrent = MutableStateFlow<NetworkMemory.NetId?>(null)
    val memoryCurrent: StateFlow<NetworkMemory.NetId?> = _memoryCurrent
    private val _memoryAuto = MutableStateFlow(true)
    val memoryAuto: StateFlow<Boolean> = _memoryAuto
    private val _doctor = MutableStateFlow(DoctorState())
    val doctor: StateFlow<DoctorState> = _doctor
    private val _trust = MutableStateFlow(TrustState())
    val trust: StateFlow<TrustState> = _trust
    private var trustFixJob: Job? = null

    private var activity: ComposeMainActivity? = null
    private var notifyUp = false

    private val stopReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { disconnect() }
    }

    init {
        Str.init(app)
        DeltaUpdateManager.setListener(updateListener)
        _lang.value = Str.lang
        _themeMode.value = store.getString("theme_mode", "auto") ?: "auto"
        _servers.value = store.servers()
        _subs.value = store.subs()
        _channel.value = loadCachedChannel()
        _saved.value = loadSaved()
        _pinned.value = loadPinned()
        _firstRun.value = Str.firstRun
        _argo.value = Argo.Cfg.fromJson(store.getJson(Argo.KEY))
        _opts.value = XrayOptions(
            loglevel = "warning",
            mtu = store.getInt("opt_mtu", 1400),
            route = store.getString("opt_route", "smart") ?: "smart",
            ads = store.getBool("opt_ads", true),
            fragTunnel = store.getBool("opt_frag", false),
            fragSize = store.getInt("opt_frag_size", 2),
            fragMs = store.getInt("opt_frag_ms", 2),
            profile = store.getString("opt_profile", "tls-sni-split") ?: "tls-sni-split",
            splitSni = store.getBool("opt_split_sni", true),
            httpHostMix = store.getBool("opt_http_mix", true),
            blockQuic = store.getBool("opt_block_quic", true),
        )
        _autoReconnect.value = store.getBool("auto_reconnect", true)
        _tgProxyOn.value = store.getBool("tg_proxy_on", false)
        _tgProxy.value = TgProxy(
            type = store.getString("tg_proxy_type", "socks") ?: "socks",
            host = store.getString("tg_proxy_host", "") ?: "",
            port = store.getInt("tg_proxy_port", 0),
            user = store.getString("tg_proxy_user", "") ?: "",
            pass = store.getString("tg_proxy_pass", "") ?: "",
            secret = store.getString("tg_proxy_secret", "") ?: "",
        )
        installProxyAuth()
        _navAnim.value = store.getBool("nav_anim", true)
        _bypass.value = Engine.getBypass().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        _current.value = store.getJson("current")?.let { runCatching { Store.jsonToServer(it) }.getOrNull() }
            ?: _servers.value.firstOrNull()
        _warpIdentity.value = store.getJson(Warp.KEY_IDENTITY)?.let { WarpIdentity.fromJson(it) }
        _warpEp.value = store.getInt("warp_ep", 0)
        _memoryAuto.value = NetworkMemory.autoApply(ctx)
        _memoryProfiles.value = NetworkMemory.profiles(ctx)
        Engine.init(app)
        runCatching {
            val filter = android.content.IntentFilter(Notifier.ACTION_DISCONNECT)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(stopReceiver, filter)
            }
        }
        viewModelScope.launch { pollLoop() }
        viewModelScope.launch {
            io.repower.vpn.core.CleanIpPool.runFailoverLoop(
                ctx = ctx,
                isHealthy = { _state.value == VpnState.CONNECTED },
                shouldWatch = {
                    userWantsVpn &&
                        !_smart.value.running &&
                        (_state.value == VpnState.NOPING || _state.value == VpnState.ERROR || _state.value == VpnState.DISCONNECTED)
                },
                isCleanIpTarget = {
                    val ap = _activeProto.value
                    val cur = _current.value
                    ap == "argo" || (cur != null && (cur.id in getPinnedCleanIpIds() || isCdnServer(cur)))
                },
                sniProvider = {
                    val cur = _current.value
                    if (_activeProto.value != "argo" && cur != null && !cur.sni.isNullOrBlank()) cur.sni!! else _argo.value.sni
                },
                onSwitch = { next ->
                    val nextIp = next.ip
                    val wasArgo = _activeProto.value == "argo"
                    saveArgo(_argo.value.copy(cleanIp = nextIp))
                    val cdnCount = applyCleanIpToCdn(nextIp)
                    say("${Str["cleanip_switched"]}: $nextIp")
                    if (wasArgo) {
                        connectArgo()
                    } else {
                        val updatedCur = _current.value
                        if (updatedCur != null) {
                            connectServer(updatedCur)
                        } else if (cdnCount > 0) {
                            connectArgo()
                        }
                    }
                },
                onPoolExhausted = {
                    if (startedBySmart && _autoReconnect.value && userWantsVpn) {
                    say(Str["cleanip_all_failed_fallback"])
                    val failedProto = _activeProto.value
                    val failedId = _current.value?.id
                    trackJob {
                        val report = Smart.probe()
                        val available = buildSet {
                            add(Protocols.WARP)
                            add(Protocols.ANTIDPI)
                            add("greentunnel")
                            if (_argo.value.valid) add("argo")
                            Protocols.ALL.filter { serversOf(it).isNotEmpty() }.forEach { add(it) }
                        }
                        val cands = Smart.candidates(report, available)
                            .filter { it != Protocols.PSIPHON && it != "fenix" && it != failedProto }
                        val healthyAltServer = _servers.value.firstOrNull {
                            it.id != failedId && it.proto != failedProto && (_pings.value[it.id] ?: -1L) > 0L
                        }
                        withContext(Dispatchers.Main) {
                            when {
                                healthyAltServer != null -> {
                                    selectServer(healthyAltServer)
                                    connectServer(healthyAltServer)
                                }
                                cands.isNotEmpty() -> {
                                    connectProto(cands.first())
                                }
                                else -> {
                                    connectPsiphon()
                                }
                            }
                        }
                    }
                    }
                },
            )
        }
        netWatcher = io.repower.vpn.core.NetworkWatcher(ctx) { _, to ->
            if (userWantsVpn && _autoReconnect.value && _state.value != VpnState.DISCONNECTED) {
                say("${Str["net_switched"]} ($to)")
                val ap = _activeProto.value
                viewModelScope.launch(Dispatchers.Main) {
                    delay(1200)
                    if (!userWantsVpn) return@launch
                    // 1.9 Network Memory: on a known network re-apply the route that worked there.
                    val net = withContext(Dispatchers.IO) {
                        runCatching { NetworkMemory.current(ctx) }.getOrNull()
                    }
                    if (net != null) _memoryCurrent.value = net
                    val remembered = if (net != null && NetworkMemory.autoApply(ctx)) {
                        withContext(Dispatchers.IO) { NetworkMemory.get(ctx, net.key) }
                    } else null
                    if (remembered != null && remembered.reliable) {
                        val ok = applyRememberedProfile(remembered, connect = true)
                        if (ok) {
                            say("${Str["nm_auto_applied"]}: ${remembered.label}")
                            logEvent("memory", "auto route ${net?.label}: ${remembered.proto}")
                            return@launch
                        }
                    }
                    when (ap) {
                        "argo" -> connectArgo()
                        Protocols.PSIPHON -> connectPsiphon()
                        else -> _current.value?.let { connectServer(it) }
                    }
                }
            }
        }.also { it.start() }
        refreshFenix()
        refreshNetworkMemory()
    }

    fun attachActivity(a: ComposeMainActivity?) { activity = a }

    override fun onCleared() {
        DeltaUpdateManager.clearListener(updateListener)
        super.onCleared()
    }

    // --------------------------------------------------------------- polling
    private suspend fun pollLoop() {
        var tick = 0
        var lastTraffic: Pair<Long, Long>? = null
        var lastAt = 0L
        var lastTotal: Pair<Long, Long>? = null
        var lastTotalAt = 0L
        while (true) {
            val raw = Engine.state()
            _rawState.value = raw
            if (raw.startsWith("connected") || raw == "noping") {
                if (_exitCountry.value.isBlank() && tick % 4 == 0) refreshExitCountry()
            } else if (_exitCountry.value.isNotBlank()) {
                _exitCountry.value = ""
            }
            val newState = when {
                raw.startsWith("connected") -> VpnState.CONNECTED
                raw == "noping" -> VpnState.NOPING
                raw == "connecting" || raw == "checking" -> VpnState.CONNECTING
                raw.startsWith("error") -> VpnState.ERROR
                else -> VpnState.DISCONNECTED
            }
            val prevState = _state.value
            _state.value = newState
            if (newState != prevState) {
                if (newState == VpnState.CONNECTED) {
                    rememberSuccessForCurrent(_activeProto.value)
                } else if (newState == VpnState.ERROR &&
                    (prevState == VpnState.CONNECTING || prevState == VpnState.CONNECTED)
                ) {
                    rememberFailureForCurrent(_activeProto.value)
                }
            }
            if (raw.startsWith("error:")) _error.value = raw.removePrefix("error:")
            else if (raw == "disconnected" || raw.startsWith("connected")) _error.value = ""
            val cur = Engine.speeds()
            _traffic.value = cur
            val now = System.currentTimeMillis()
            val prev = lastTraffic
            if (prev != null && now > lastAt) {
                val dt = now - lastAt
                var d = ((cur.first - prev.first).coerceAtLeast(0L) * 1000L) / dt
                var u = ((cur.second - prev.second).coerceAtLeast(0L) * 1000L) / dt
                if (d == 0L && u == 0L) {
                    // per-UID counters are unavailable on some devices: use device totals
                    val tot = android.net.TrafficStats.getTotalRxBytes() to
                        android.net.TrafficStats.getTotalTxBytes()
                    val pt = lastTotal
                    if (pt != null && now > lastTotalAt) {
                        val dt2 = now - lastTotalAt
                        d = ((tot.first - pt.first).coerceAtLeast(0L) * 1000L) / dt2
                        u = ((tot.second - pt.second).coerceAtLeast(0L) * 1000L) / dt2
                    }
                    lastTotal = tot
                    lastTotalAt = now
                } else {
                    lastTotal = null
                }
                if (d > 0L || u > 0L) _speed.value = d to u
            }
            lastTraffic = cur
            lastAt = now
            val up = _state.value == VpnState.CONNECTED || _state.value == VpnState.NOPING
            // our notification (app icon) must be on screen while connecting too, not only
            // after the tunnel is up
            val show = up || _state.value == VpnState.CONNECTING
            if (show != notifyUp) {
                notifyUp = show
                Notifier.update(ctx, show)
            } else if (show && tick % 6 == 0) {
                // keep our notification (app icon + Disconnect) on top
                Notifier.update(ctx, true)
            }
            if (_state.value == VpnState.CONNECTED) {
                if (_freePrompt.value != null) _freePrompt.value = null
                val curKey = "${_activeProto.value}|${_argo.value.cleanIp}|${_current.value?.id.orEmpty()}"
                if (curKey != lastSavedGoodKey) {
                    lastSavedGoodKey = curKey
                    io.repower.vpn.core.ConfigRollback.saveGoodState(
                        ctx = ctx,
                        proto = _activeProto.value,
                        cleanIp = _argo.value.cleanIp,
                        argoJson = _argo.value.toJson().toString(),
                        serverId = _current.value?.id,
                    )
                }
            }
            if (tick++ % 3 == 0) {
                val log = VpnEngine.nativeLog()
                // only publish when it really changed - every emission re-composes the log page
                if (log != _nativeLog.value) _nativeLog.value = log
                // a config name is only shown for manual-config protocols; WARP, Psiphon,
                // Argo, Firefox and anti-DPI never get a config name under their icon
                val ap = _activeProto.value
                val manual = ap == Protocols.VLESS || ap == Protocols.VMESS ||
                    ap == Protocols.TROJAN || ap == Protocols.SS ||
                    ap == Protocols.SOCKS || ap == Protocols.HTTP
                _activeLabel.value = if (tunnelUp() && manual) {
                    readActiveLabel().ifBlank { _current.value?.name ?: "" }
                } else {
                    ""
                }
            }
            delay(700)
        }
    }

    /** Asks the exit server's country through the running tunnel; silent on failure. */
    private fun refreshExitCountry() {
        trackJob {
            val body = runCatching {
                httpGetVia("http://ip-api.com/json/?fields=countryCode,country", MODE_HTTP_PROXY)
            }.getOrNull() ?: return@trackJob
            val o = runCatching { org.json.JSONObject(body) }.getOrNull() ?: return@trackJob
            val code = o.optString("countryCode", "")
            val name = o.optString("country", "")
            if (code.isNotBlank()) _exitCountry.value = "$code|$name"
        }
    }

    private fun tunnelUp(): Boolean {
        val s = Engine.state()
        return s.startsWith("connected") || s == "noping"
    }

    private fun fail(e: Throwable) {
        _error.value = e.message ?: e.javaClass.simpleName
    }

    /** Opens a link (for example the Telegram channel of a config author). */
    fun openUrl(url: String) {
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun say(msg: String) { _toast.value = msg }

    fun clearToast() { _toast.value = "" }

    // ------------------------------------------------------- free config guard
    /** A config that came from one of the built-in free subscriptions. */
    fun isFree(cfg: ServerConfig): Boolean {
        if (cfg.manual) return false
        val src = cfg.src ?: return false
        if (src == "manual" || src == "clip" || src == "qr") return false
        if (!src.startsWith("sub:")) return false
        val url = src.removePrefix("sub:")
        return BuiltinSubs.ALL.any { it.first == url }
    }

    /** Security gate for free configs: TLS/Reality only, no plain proxies, no local hosts. */
    private fun secureConfig(cfg: ServerConfig): Boolean {
        if (cfg.proto == Protocols.SOCKS || cfg.proto == Protocols.HTTP) return false
        val secure = cfg.tls || cfg.security == "tls" || cfg.security == "reality"
        if (!secure) return false
        val h = cfg.host.lowercase()
        if (h.isBlank() || h == "localhost" || h.startsWith("127.") || h.startsWith("10.") ||
            h.startsWith("192.168.") || h.startsWith("169.254.") || h == "::1"
        ) return false
        if (cfg.tls && cfg.sni.isNullOrBlank()) return false
        return true
    }

    private val _freePrompt = MutableStateFlow<ServerConfig?>(null)
    val freePrompt: StateFlow<ServerConfig?> = _freePrompt
    private var freeApproved = false
    private val approvedFreeIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** The user accepted the warning: connect and watch for a fallback. */
    fun approveFree() {
        val cfg = _freePrompt.value ?: return
        _freePrompt.value = null
        freeApproved = true
        connectServer(cfg)
        freeFallbackWatch(cfg.id)
    }

    fun dismissFree() { _freePrompt.value = null }

    /** A free config that never comes up falls back to Firefox VPN (only if signed in), then Psiphon. */
    private fun freeFallbackWatch(expectedId: String) {
        // Fallback is strictly limited to Smart Connect; manual/free configs never auto-jump to Firefox.
        if (!startedBySmart) return
        trackJob {
            delay(15_000)
            if (!startedBySmart || _current.value?.id != expectedId || tunnelUp()) return@trackJob
            withContext(Dispatchers.Main) {
                _toast.value = Str["free_fallback_psi"]
                connectPsiphon()
            }
        }
    }

    // -------------------------------------------------------------- permission
    /** Every connect path goes through the Android VPN permission dialog. */

    private fun trackJob(block: suspend CoroutineScope.() -> Unit): Job {
        val j = viewModelScope.launch(Dispatchers.IO) { block() }
        liveJobs.add(j)
        return j
    }

    private fun stopLiveJobs() {
        val copy = liveJobs.toList()
        liveJobs.clear()
        copy.forEach { runCatching { it.cancel() } }
        // a cancelled Doctor / Trust job must not leave its screen stuck on "running"
        if (_doctor.value.running || _doctor.value.testing.isNotBlank()) {
            _doctor.value = _doctor.value.copy(running = false, testing = "")
        }
        // Keep an in-flight Trust Center remediation visible: connectServer() calls
        // stopLiveJobs() while restarting the tunnel for that very fix.
        if (_trust.value.running) _trust.value = _trust.value.copy(running = false)
    }

    private fun gate(action: () -> Unit) {
        val a = activity
        if (a != null) a.connectWithPermission(action) else action()
    }

    // ---------------------------------------------------------------- servers
    fun acceptShared(text: String) {
        sharedHandled = true
        val parsed = LinkParser.parse(text) ?: return
        addServer(parsed)
    }

    fun addServer(cfg: ServerConfig) {
        _servers.value = mergeServers(_servers.value, listOf(cfg))
        persistServers()
    }

    fun addMany(list: List<ServerConfig>) {
        _servers.value = mergeServers(_servers.value, list)
        persistServers()
    }

    fun removeServer(id: String) {
        _servers.value = _servers.value.filterNot { it.id == id }
        if (_current.value?.id == id) _current.value = _servers.value.firstOrNull()
        persistServers()
    }

    fun removeAllServers() {
        _servers.value = emptyList()
        _current.value = null
        _pings.value = emptyMap()
        persistServers()
        store.remove("current")
    }

    fun selectServer(cfg: ServerConfig) {
        _current.value = cfg
        store.putJson("current", Store.serverToJson(cfg))
    }

    fun serversOf(proto: String): List<ServerConfig> = _servers.value.filter { it.proto == proto }

    private fun persistServers() = store.saveServers(_servers.value)

    private fun mergeServers(old: List<ServerConfig>, add: List<ServerConfig>): List<ServerConfig> {
        fun key(s: ServerConfig) = listOf(
            s.proto, s.host, s.port.toString(), s.uuid ?: "", s.password ?: "",
            s.path ?: "", s.sni ?: "", s.net ?: "", s.method ?: "", s.peer ?: "",
        ).joinToString("|")
        val map = LinkedHashMap<String, ServerConfig>()
        old.forEach { map[key(it)] = it }
        add.forEach { map[key(it)] = it.copy(id = map[key(it)]?.id ?: it.id) }
        return map.values.toList()
    }

    // --------------------------------------------------------------- connects
    /**
     * Fenix keeps its own keeper thread alive and Psiphon its own binary - either of them
     * would fight a manual config. Whatever is not the picked method is stopped first.
     */
    /** True when something really listens on the local Psiphon SOCKS port. */
    private fun psiphonPortAlive(port: Int): Boolean =
        port > 0 && VpnEngine.tcpPing("127.0.0.1", port, 800) >= 0

    private fun stopOthers(keep: String) {
        if (keep != "fenix") Fenix.stop()
        if (keep != Protocols.PSIPHON) Engine.psiphon(false)
        if (keep != "greentunnel") GreenTunnel.stop()
    }

    fun connect() {
        val cfg = _current.value ?: return
        connectServer(cfg)
    }

    fun connectServer(cfg: ServerConfig) = gate {
        userWantsVpn = true
        if (!_smart.value.running) startedBySmart = false
        logEvent("vpn", "connecting · " + cfg.proto + " · " + cfg.name.ifBlank { cfg.host })
        val alreadyUp = tunnelUp() && _current.value?.id == cfg.id
        if (isFree(cfg) && !freeApproved && cfg.id !in approvedFreeIds && !alreadyUp) {
            _freePrompt.value = cfg
            return@gate
        }
        _freePrompt.value = null
        if (freeApproved) approvedFreeIds.add(cfg.id)
        freeApproved = false
        stopLiveJobs()
        trackJob {
            runCatching {
                stopOthers(cfg.proto)
                bumpNotification()
                _activeProto.value = cfg.proto
                freeBridge()
                // drop the running core/tun so this tunnel starts on a clean service
                if (tunnelUp()) {
                    Engine.disconnect()
                    delay(1200)
                }
                if (cfg.proto == Protocols.WARP) {
                    Engine.connect(Warp.asServer(), _opts.value, warpIdentity())
                } else {
                    Engine.connect(cfg, _opts.value)
                }
            }.onSuccess {
                logEvent("vpn", "started · " + cfg.proto)
            }.onFailure {
                logEvent("vpn", "failed · " + (it.message ?: it.javaClass.simpleName))
                fail(it)
            }
        }
    }

    fun disconnect() {
        _freePrompt.value = null
        userWantsVpn = false
        startedBySmart = false
        trustFixJob?.cancel()
        trustFixJob = null
        if (_trust.value.fixing.isNotBlank()) _trust.value = _trust.value.copy(fixing = "")
        logEvent("vpn", "disconnected")
        stopLiveJobs()
        Fenix.stop()
        GreenTunnel.stop()
        _activeProto.value = ""
        Engine.disconnect()
        _error.value = ""
    }

    /** Local anti-DPI SOCKS proxy — no server needed. */
    fun connectAntiDpi() = gate {
        val srv = ServerConfig(
            id = "__antidpi__", proto = Protocols.ANTIDPI,
            name = Str["proto_antidpi"], host = "127.0.0.1", port = 10811,
        )
        trackJob {
            runCatching {
                stopOthers(Protocols.ANTIDPI)
                bumpNotification()
                _activeProto.value = Protocols.ANTIDPI
                freeBridge()
                Engine.connect(srv, _opts.value)
            }.onFailure { fail(it) }
        }
    }

    /** Green Tunnel - local SOCKS with DoH + fragmented TLS, no server needed. */
    fun connectGreenTunnel() = gate {
        trackJob {
            runCatching {
                stopOthers("greentunnel")
                bumpNotification()
                _activeProto.value = "greentunnel"
                freeBridge()
                if (!GreenTunnel.start()) throw RuntimeException("Green Tunnel: port ${GreenTunnel.SOCKS_PORT} busy")
                val srv = ServerConfig(
                    id = "__greentunnel__", proto = Protocols.SOCKS,
                    name = "Green Tunnel", host = "127.0.0.1", port = GreenTunnel.SOCKS_PORT,
                )
                Engine.connect(srv, _opts.value)
            }.onFailure { fail(it) }
        }
    }
    /** Cloudflare WARP — registers an identity on first use. */
    fun connectWarp() = gate {
        trackJob {
            runCatching {
                stopOthers(Protocols.WARP)
                bumpNotification()
                _activeProto.value = Protocols.WARP
                freeBridge()
                Engine.connect(Warp.asServer(), _opts.value, warpIdentity())
            }.onFailure { fail(it) }
        }
    }

    fun resetWarpIdentity() {
        store.remove(Warp.KEY_IDENTITY)
        _warpIdentity.value = null
    }

    /** Psiphon: start the binary, wait for its SOCKS port, then tunnel through it. */
    fun connectPsiphon() = gate {
        android.util.Log.i("Repower", "Psiphon: connect requested")
        stopLiveJobs()
        trackJob {
            runCatching {
                stopOthers(Protocols.PSIPHON)
                bumpNotification()
                _activeProto.value = Protocols.PSIPHON
                freeBridge()
                if (tunnelUp()) {
                    Engine.disconnect()
                    delay(1200)
                }

                // starts a clean Psiphon instance and returns nothing; the caller waits for the port
                suspend fun startEngine() {
                    var guard = 0
                    while (guard < 6 && psiphonPortAlive(VpnEngine.psiphonPort())) {
                        guard++
                        Engine.psiphon(false)
                        delay(1000)
                    }
                    android.util.Log.i("Repower", "Psiphon: starting engine")
                    Engine.psiphon(true)
                }

                suspend fun waitPort(ms: Int): Int {
                    var waited = 0
                    while (waited < ms) {
                        delay(1000)
                        waited += 1000
                        val p = VpnEngine.psiphonPort()
                        if (psiphonPortAlive(p)) return p
                    }
                    return 0
                }

                // 1) plain Psiphon, no base tunnel
                startEngine()
                var port = waitPort(60_000)
                android.util.Log.i("Repower", "Psiphon: port after wait = " + port)

                // 2) the network blocks Psiphon's own servers: bring up a base tunnel (WARP)
                //    first, so the binary can reach them - the same trick Firefox VPN uses
                if (port <= 0) {
                    android.util.Log.i("Repower", "Psiphon: no port, bringing up a base tunnel")
                    Engine.connect(Warp.asServer(), _opts.value, warpIdentity())
                    var w = 0
                    while (!tunnelUp() && w < 20_000) {
                        delay(1000)
                        w += 1000
                    }
                    val baseUp = tunnelUp()
                    android.util.Log.i("Repower", "Psiphon: base tunnel up = " + baseUp)
                    if (baseUp) {
                        Engine.psiphon(false)
                        delay(2000)
                        startEngine()
                        port = waitPort(60_000)
                        android.util.Log.i("Repower", "Psiphon: port after base tunnel = " + port)
                    }
                }
                if (port <= 0) {
                    val nat = runCatching { VpnEngine.nativeLog() }.getOrDefault("")
                    android.util.Log.e("Repower", "Psiphon: no SOCKS port. native log: " + nat)
                    throw IllegalStateException("Psiphon: timeout")
                }

                val cfg = ServerConfig(
                    id = "__psiphon__", proto = Protocols.SOCKS,
                    name = "Psiphon", host = "127.0.0.1", port = port,
                )
                Engine.connect(cfg, _opts.value)
                var w2 = 0
                while (!tunnelUp() && w2 < 20_000) {
                    delay(1000)
                    w2 += 1000
                }
                android.util.Log.i("Repower", "Psiphon: tunnel up = " + tunnelUp())
            }.onFailure { fail(it) }
        }
    }

    fun stopPsiphon() = Engine.psiphon(false)

    // ------------------------------------------------------------------ argo
    fun saveArgo(cfg: Argo.Cfg) {
        _argo.value = cfg
        store.putJson(Argo.KEY, cfg.toJson())
    }

    fun switchToNextCleanIp(): String? {
        val next = io.repower.vpn.core.CleanIpPool.nextEntry(ctx) ?: return null
        val ip = next.ip
        saveArgo(_argo.value.copy(cleanIp = ip))
        applyCleanIpToCdn(ip)
        say("${Str["cleanip_switched"]}: $ip")
        return ip
    }

        fun isCleanIpCandidate(s: ServerConfig): Boolean {
        val allowed = setOf("vless", "vmess", "trojan", "ss", "shadowsocks")
        val p = s.proto.lowercase()
        val sec = s.security.orEmpty().lowercase()
        return p in allowed && sec != "reality"
    }

    fun isCdnServer(s: ServerConfig): Boolean {
        if (!isCleanIpCandidate(s)) return false
        val cdnNets = setOf("ws", "grpc", "xhttp", "splithttp", "httpupgrade", "h2")
        val n = s.net.orEmpty().lowercase()
        return n in cdnNets
    }

    private fun getPinnedCleanIpIds(): Set<String> {
        val sp = ctx.getSharedPreferences("cleanip_cfg", Context.MODE_PRIVATE)
        return sp.getStringSet("pinned_server_ids", emptySet())?.toSet() ?: emptySet()
    }

    private fun savePinnedCleanIpIds(ids: Set<String>) {
        val sp = ctx.getSharedPreferences("cleanip_cfg", Context.MODE_PRIVATE)
        sp.edit().putStringSet("pinned_server_ids", ids).apply()
    }

    /** Apply Cloudflare Clean IP to selected VLESS/VMess/Trojan/SS servers. */
    fun applyCleanIpToServers(cleanIp: String, targetIds: Set<String>): Int {
        val ip = cleanIp.trim()
        if (ip.isBlank() || targetIds.isEmpty()) return 0
        savePinnedCleanIpIds(targetIds)
        var count = 0
        val updated = _servers.value.map { s ->
            if (s.id in targetIds && isCleanIpCandidate(s)) {
                val origDomain = s.sni?.takeIf { it.isNotBlank() }
                    ?: s.wsHost?.takeIf { it.isNotBlank() }
                    ?: s.host
                count++
                val next = s.copy(
                    host = ip,
                    sni = if (s.tls) origDomain else s.sni,
                    wsHost = s.wsHost?.takeIf { it.isNotBlank() } ?: origDomain,
                )
                if (_current.value?.id == s.id) _current.value = next
                next
            } else {
                s
            }
        }
        if (count > 0) {
            _servers.value = updated
            persistServers()
        }
        return count
    }

    /** Apply Cloudflare Clean IP to pinned servers + obvious CDN servers (used by Auto-Failover). */
    fun applyCleanIpToCdn(cleanIp: String): Int {
        val pinned = getPinnedCleanIpIds()
        val ids = _servers.value
            .filter { isCleanIpCandidate(it) && (it.id in pinned || isCdnServer(it)) }
            .map { it.id }
            .toSet()
        return applyCleanIpToServers(cleanIp, ids)
    }

    fun connectArgo() = gate {
        userWantsVpn = true
        if (!_smart.value.running) startedBySmart = false
        val c = _argo.value
        if (!c.valid) {
            _error.value = Str["argo_need"]
            return@gate
        }
        trackJob {
            runCatching {
                stopOthers("argo")
                bumpNotification()
                _activeProto.value = "argo"
                freeBridge()
                if (tunnelUp()) {
                    Engine.disconnect()
                    delay(1200)
                }
                Engine.connect(Argo.asServer(c), _opts.value)
            }.onFailure { fail(it) }
        }
    }

    // ----------------------------------------------------------------- fenix
    fun refreshFenix() {
        trackJob {
            val st = Fenix.status(ctx)
            _fenixSignedIn.value = st?.optBoolean("signedIn", false) ?: false
            _fenixStatus.value = when {
                st == null -> Str["fenix_signed_out"]
                st.optBoolean("signedIn", false) -> {
                    val email = st.optString("email", "")
                    val rem = st.optLong("quotaRemaining", -1L)
                    if (rem > 0) "$email · ${fmtGB(rem)}" else email
                }
                else -> Str["fenix_signed_out"]
            }
        }
    }

    fun fenixLogin() {
        activity?.let { Fenix.startAuth(it) }
    }

    /**
     * Firefox VPN needs the Mozilla API, which is usually unreachable without a tunnel.
     * So a base tunnel (WARP) is established first, then FenixEngine takes over.
     * The attempt gets a full FENIX_WINDOW_MS (2 minutes): the anti-DPI bridge stays up for
     * the whole window and the connect is retried inside it - never less.
     */
    fun connectFenix() = gate {
        startedBySmart = false
        stopLiveJobs()
        trackJob {
            runCatching {
                if (!Fenix.signedIn(ctx)) throw IllegalStateException(Str["fenix_need_account"])
                stopOthers("fenix")
                bumpNotification()
                _activeProto.value = "fenix"
                // drop the running core/tun so the base tunnel starts clean
                if (tunnelUp()) {
                    Engine.disconnect()
                    delay(1200)
                }

                // Firefox VPN starts its own core on 127.0.0.1:10809, so the base path must
                // be a REAL tunnel: the local anti-DPI bridge also needs that port and made
                // the Fenix tunnel fail with "failed to listen TCP on 10809".
                // Mozilla is often reachable without any tunnel - then no base tunnel is
                // needed at all and Firefox VPN can start right away.
                var ready = tunnelUp() ||
                    runCatching { httpGetVia("https://vpn.mozilla.org", MODE_DIRECT) }.isSuccess
                if (!ready) {
                    // 2) Cloudflare WARP - registering an identity and shaking hands is slow
                    say(Str["fenix_bootstrap"])
                    Engine.connect(Warp.asServer(), _opts.value, warpIdentity())
                    var waited = 0
                    while (!tunnelUp() && waited < 45_000) {
                        delay(1000)
                        waited += 1000
                    }
                    ready = tunnelUp()
                }
                if (!ready) {
                    // 3) Psiphon: the binary finds a reachable server itself, so the first
                    //    Firefox VPN connection needs no manual config
                    say(Str["fenix_bootstrap"])
                    android.util.Log.i("Repower", "Psiphon: starting engine")
                    Engine.psiphon(true)
                    var port = 0
                    var waited = 0
                    while (!psiphonPortAlive(port) && waited < 60_000) {
                        delay(1000)
                        waited += 1000
                        port = VpnEngine.psiphonPort()
                    }
                    if (psiphonPortAlive(port)) {
                        Engine.connect(
                            ServerConfig(
                                id = "__fenix_base__",
                                proto = Protocols.SOCKS,
                                name = "Psiphon",
                                host = "127.0.0.1",
                                port = port,
                            ),
                            _opts.value,
                        )
                        waited = 0
                        while (!tunnelUp() && waited < 20_000) {
                            delay(1000)
                            waited += 1000
                        }
                        ready = tunnelUp()
                    }
                }
                if (!ready) throw IllegalStateException(Str["fenix_no_tunnel"])
                // the route check is skipped on purpose - Fenix.connect() decides itself

                // Fenix.connect() starts a new connect thread and cancels the previous one,
                // so it must not be called in a tight loop - two attempts, 45 s apart.
                // Always kill the bootstrap Psiphon afterwards, even when an exception is thrown.
                try {
                    val deadline = System.currentTimeMillis() + FENIX_WINDOW_MS
                    var attempts = 0
                    while (System.currentTimeMillis() < deadline && attempts < 2) {
                        attempts++
                        Fenix.connect(ctx)
                        var waited = 0
                        while (waited < 45_000 && System.currentTimeMillis() < deadline) {
                            delay(1000)
                            waited += 1000
                            // wait for the real tunnel, not just for the label Fenix sets
                            // before the VPN permission/service is actually started
                            if (tunnelUp() && readActiveLabel().isNotBlank()) break
                        }
                        if (tunnelUp() && readActiveLabel().isNotBlank()) break
                    }
                } finally {
                    // never leave the bootstrap Psiphon behind
                    Engine.psiphon(false)
                }
            }.onFailure { fail(it) }
        }
    }

    /**
     * The native service posts its own notification right after the connect intent, so our
     * notification (app icon) is re-posted a few times during the first seconds.
     */
    private fun bumpNotification() {
        trackJob {
            // The native service posts its own notification a few ms after the connect
            // intent. Re-posting ours very quickly keeps its plain square icon on screen
            // for a blink only.
            Notifier.update(ctx, true)
            for (step in listOf(
                30L, 30L, 40L, 50L, 60L, 80L, 100L, 120L, 150L, 200L, 250L, 300L, 400L,
            )) {
                delay(step)
                Notifier.update(ctx, true)
            }
        }
    }


    /** Fastest config that passed the health test - used as the base tunnel for Firefox VPN. */
    private fun bestBaseConfig(): ServerConfig? =
        _servers.value
            .filter {
                it.proto != Protocols.PSIPHON &&
                    it.proto != Protocols.WARP &&
                    it.proto != Protocols.ANTIDPI &&
                    (_pings.value[it.id] ?: -1L) > 0L
            }
            .minByOrNull { _pings.value[it.id] ?: Long.MAX_VALUE }

    /** True when the Mozilla API answers through the local proxy on 127.0.0.1:10809. */
    private fun mozillaReachable(): Boolean = runCatching {
        val c = (
            URL("https://vpn.mozilla.org/api/v1/fpn")
                .openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))) as HttpURLConnection
            ).apply {
            connectTimeout = 8000
            readTimeout = 8000
            requestMethod = "HEAD"
            setRequestProperty("User-Agent", "RepowerVPN/1.5")
        }
        val code = c.responseCode
        c.disconnect()
        code > 0
    }.getOrDefault(false)

    /** Keeps the bridge up until the tunnel is really up or the full 2-minute window ends. */
    private fun watchBridge(deadline: Long) {
        trackJob {
            while (System.currentTimeMillis() < deadline) {
                delay(500)
                if (tunnelUp()) break
            }
            LocalBridge.stop()
            if (Engine.state() == BRIDGE_STATE) VpnEngine.spoofState("disconnected")
        }
    }

    fun stopFenix() = Fenix.stop()

    private fun fmtGB(bytes: Long): String =
        String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)

    private suspend fun warpIdentity(): WarpIdentity {
        val stored = _warpIdentity.value
            ?: store.getJson(Warp.KEY_IDENTITY)?.let { WarpIdentity.fromJson(it) }
        val idt = stored ?: run {
            // api.cloudflareclient.com is usually filtered; the anti-DPI proxy gives the
            // registration a fragmented-TLS path to it.
            VpnEngine.startAntiDpi(XrayConfig.antidpiOpts(_opts.value).toString())
            Warp.registerSmart(viaTunnel = tunnelUp())
        }.also {
            store.putJson(Warp.KEY_IDENTITY, it.toJson())
            _warpIdentity.value = it
        }
        return idt.copy(epIdx = _warpEp.value)
    }

    /**
     * Real check of the WARP path: through the tunnel when it is up, otherwise a TCP connect
     * to the selected endpoint.
     */
    fun testWarp() {
        if (_warpTest.value.running) return
        trackJob {
            _warpTest.value = WarpTest(running = true)
            val start = System.currentTimeMillis()
            val viaTunnel = tunnelUp()
            val ok = if (viaTunnel) {
                runCatching { httpGetVia("https://www.gstatic.com/generate_204", MODE_HTTP_PROXY) }.isSuccess
            } else {
                val ep = Warp.EPS.getOrNull(_warpEp.value) ?: Warp.EPS.first()
                val host = ep.substringBefore(':')
                val port = ep.substringAfter(':', "443").toIntOrNull() ?: 443
                VpnEngine.tcpPing(host, port, 4000) >= 0
            }
            _warpTest.value = WarpTest(false, ok, System.currentTimeMillis() - start, viaTunnel)
        }
    }

    fun setWarpEndpoint(index: Int) {
        _warpEp.value = index
        store.putInt("warp_ep", index)
    }

    /**
     * Checks updates/release-manifest.json (then GitHub Releases as fallback) through the
     * verified native updater, which also matches a delta patch to the exact installed base
     * APK hash and falls back to the full APK.
     */
    fun checkUpdate() {
        _updateInfo.value = Str["update_checking"]
        _updateState.value = UpdateState(status = "checking")
        val act = activity
        if (act == null) {
            _updateState.value = UpdateState(status = "failed")
            return
        }
        DeltaUpdateManager.start(act, "compose")
    }

    /** Downloads the pending update (delta or full APK), verifies it and opens Android's installer. */
    fun installUpdate() {
        val act = activity
        if (act == null) {
            _updateState.value = _updateState.value.copy(status = "failed")
            return
        }
        DeltaUpdateManager.installPending(act)
    }

    /** Connect the protocol the user picked on its own screen. */
    fun connectProto(proto: String, cfg: ServerConfig? = null) {
        when (proto) {
            Protocols.ANTIDPI -> connectAntiDpi()
            "greentunnel" -> connectGreenTunnel()
            Protocols.WARP -> connectWarp()
            Protocols.PSIPHON -> connectPsiphon()
            "argo" -> connectArgo()
            "fenix" -> connectFenix()
            else -> {
                val s = cfg ?: serversOf(proto).minByOrNull { _pings.value[it.id] ?: Long.MAX_VALUE }
                if (s != null) {
                    selectServer(s)
                    connectServer(s)
                } else {
                    _error.value = Str["no_servers_of"]
                }
            }
        }
    }

    // ---------------------------------------------------------- smart connect
    fun smartConnect() {
        if (_smart.value.running) return
        smartJob = trackJob {
            _smart.value = SmartState(running = true, step = 1)
            val report = Smart.probe()
            _smart.value = SmartState(running = true, step = 2, report = report)
            delay(400)
            _smart.value = SmartState(running = true, step = 3, report = report)
            delay(400)
            if (!report.internet) {
                _smart.value = SmartState(running = false, step = 5, report = report, failed = true)
                _error.value = Str["smart_no_internet"]
                return@trackJob
            }
            _smart.value = SmartState(running = true, step = 4, report = report)

            // Psiphon and Firefox VPN (Fenix) are never part of Smart Connect: they run
            // only when the user picks them by hand.
            val available = buildSet {
                add(Protocols.WARP)
                add(Protocols.ANTIDPI)
                add("greentunnel")
                if (_argo.value.valid) add("argo")
                Protocols.ALL.filter { serversOf(it).isNotEmpty() }.forEach { add(it) }
            }
            val cands = Smart.candidates(report, available)
                .filter { it != Protocols.PSIPHON && it != "fenix" }
                .toMutableList()
                .apply {
                    if ("argo" in available && "argo" !in this) add("argo")
                }
            // 1.9 Network Memory: on this network prefer the route that already worked.
            val net = withContext(Dispatchers.IO) {
                runCatching { NetworkMemory.current(ctx) }.getOrNull()
            }
            val remembered = if (net != null) {
                withContext(Dispatchers.IO) { NetworkMemory.get(ctx, net.key) }
            } else null
            if (net != null) _memoryCurrent.value = net
            if (remembered?.reliable == true) {
                val ordered = NetworkMemory.prefer(cands, remembered)
                cands.clear()
                cands.addAll(ordered)
            }
            if (cands.isEmpty()) {
                _smart.value = SmartState(running = false, step = 5, report = report, failed = true)
                return@trackJob
            }
            if (tunnelUp() || Engine.state() == BRIDGE_STATE) {
                // a tunnel is already running (or Firefox is still connecting): never stack
                _smart.value = SmartState(
                    running = false,
                    step = 5,
                    report = report,
                    picked = _current.value?.proto ?: "fenix",
                )
                return@trackJob
            }
            val picked = cands.first()
            _smart.value = SmartState(running = true, step = 5, report = report, picked = picked)
            Fenix.stop()
            freeBridge()
            startedBySmart = true
            withContext(Dispatchers.Main) {
                val mem = remembered
                if (mem == null || !mem.reliable || mem.proto != picked ||
                    !applyRememberedProfile(mem, connect = true)
                ) {
                    connectProto(picked)
                }
            }
            delay(1200)
            _smart.value = SmartState(running = false, step = 5, report = report, picked = picked)
        }
    }

    fun cancelSmart() {
        smartJob?.cancel()
        smartJob = null
        stopLiveJobs()
        _smart.value = SmartState()
    }

    /** The single connect button: connect when nothing runs, otherwise really stop everything. */
    fun toggleSmart() {
        val raw = Engine.state()
        val busy = _smart.value.running ||
            _state.value == VpnState.CONNECTING ||
            _state.value == VpnState.CONNECTED ||
            _state.value == VpnState.NOPING ||
            _activeProto.value.isNotBlank() ||
            raw == "connecting" || raw == "checking" ||
            raw.startsWith("connected") || raw == "noping"
        if (busy) {
            cancelSmart()
            disconnect()
        } else {
            smartConnect()
        }
    }

    /**
     * Home: the user picked a protocol by hand. Smart Connect stops and the picked
     * protocol connects on its own - Psiphon / Firefox VPN / Argo / WARP never run
     * through Smart.
     */
    fun pickProtocol(proto: String) {
        cancelSmart()
        connectProto(proto)
    }

    /** Measures the network without connecting anything (Lab diagnostics). */
    fun runDiagnostics() {
        if (_smart.value.running) return
        trackJob {
            _smart.value = SmartState(running = true, step = 1)
            val r = Smart.probe()
            _smart.value = SmartState(running = false, step = 5, report = r)
        }
    }

    // ------------------------------------------------------------------ ping
    fun pingServer(cfg: ServerConfig) {
        trackJob {
            val ms = Engine.tcpPing(cfg.host, cfg.port)
            withContext(Dispatchers.Main) { _pings.value = _pings.value + (cfg.id to ms) }
        }
    }

    fun pingAll(list: List<ServerConfig> = _servers.value) {
        list.forEach { pingServer(it) }
    }

    // ------------------------------------------------------------------ subs
    fun addSub(url: String, name: String) {
        if (_subs.value.none { it.first == url }) {
            _subs.value = _subs.value + (url to name)
            store.saveSubs(_subs.value)
        }
        fetchSub(url, name)
    }

    fun removeSub(url: String) {
        _subs.value = _subs.value.filterNot { it.first == url }
        store.saveSubs(_subs.value)
    }

    fun fetchSub(url: String, name: String) {
        trackJob {
            runCatching {
                val body = subFetch(url)
                val list = LinkParser.parseMany(body).map { it.copy(src = "sub:$url") }
                if (list.isEmpty()) {
                    _error.value = "sub: ${Str["no_servers_of"]}"
                } else {
                    // fast health test in the background: TCP first, then xray end-to-end
                    val alive = healthCheck(list, BuiltinSubs.ALL.any { it.first == url })
                    if (alive.isEmpty()) {
                        _error.value = "sub: ${Str["sub_none_alive"]}"
                    } else {
                        // repower-fixes-v19: never destroy what the user already has -
                        // healthy servers are merged in, the old ones stay (Radical 0 and
                        // every other Telegram subscription keep working)
                        _servers.value = mergeServers(_servers.value, alive)
                        persistServers()
                    }
                }
            }.onFailure { fail(it) }
        }
    }

    /**
     * Subscription download that works for a user who has no VPN at all:
     *   1. the running tunnel (xray http-in on 10809)
     *   2. the local anti-DPI SOCKS proxy (10811) with several packet profiles
     *   3. the local HTTP bridge (10809) in front of that proxy
     *   4. a plain direct connection
     */
    private fun subFetch(url: String): String {
        var last: Throwable? = null
        if (tunnelUp()) {
            try { return httpGetVia(url, MODE_HTTP_PROXY) } catch (e: Throwable) { last = e }
        }
        for (opts in antiDpiVariants()) {
            VpnEngine.startAntiDpi(opts.toString())
            try { return httpGetVia(url, MODE_SOCKS) } catch (e: Throwable) { last = e }
        }
        if (ensureBridge()) {
            try { return httpGetVia(url, MODE_HTTP_PROXY) } catch (e: Throwable) { last = e }
        }
        try { return httpGet(url) } catch (e: Throwable) { last = e }
        throw (last ?: IllegalStateException("subscription unreachable"))
    }

    /**
     * Keeps only the servers that answer both tests inside [HEALTH_TIMEOUT_MS]:
     * a plain TCP connect and an xray end-to-end delay through the real config.
     */
    private suspend fun healthCheck(list: List<ServerConfig>, strict: Boolean = false): List<ServerConfig> {
        val gate = Semaphore(HEALTH_PARALLEL)
        val checked = if (strict) list.filter { secureConfig(it) } else list
        val results = coroutineScope {
            checked.map { cfg ->
                async {
                    gate.withPermit {
                        val tcp = withTimeoutOrNull(HEALTH_TIMEOUT_MS.toLong()) {
                            VpnEngine.tcpPing(cfg.host, cfg.port, HEALTH_TIMEOUT_MS)
                        } ?: -1L
                        if (tcp < 0) return@withPermit null
                        val xray = withTimeoutOrNull(HEALTH_TIMEOUT_MS.toLong()) {
                            Engine.e2ePing(cfg, _opts.value)
                        } ?: -1L
                        if (xray <= 0) return@withPermit null
                        if (strict && xray > FREE_MAX_PING_MS) return@withPermit null
                        cfg to xray
                    }
                }
            }.awaitAll()
        }
        val out = results.filterNotNull()
        val map = out.associate { it.first.id to it.second }
        withContext(Dispatchers.Main) { _pings.value = _pings.value + map }
        return out.map { it.first }
    }

    fun refreshAllSubs() = _subs.value.forEach { (u, n) -> fetchSub(u, n) }

    private fun httpGet(url: String, useBridge: Boolean = false): String {
        fun open(viaTunnel: Boolean): HttpURLConnection {
            val u = URL(url)
            return if (viaTunnel) {
                u.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))) as HttpURLConnection
            } else {
                u.openConnection() as HttpURLConnection
            }
        }
        var lastErr: Throwable? = null
        // transports, in order: tunnel (xray http-in) -> anti-DPI bridge -> direct
        val plans: List<Pair<Boolean, Boolean>> = buildList {
            if (tunnelUp()) add(true to false)
            if (useBridge) add(true to true)
            add(false to false)
        }
        for ((viaTunnel, bridge) in plans) {
            try {
                if (bridge && !ensureBridge()) continue
                val conn = open(viaTunnel)
                conn.connectTimeout = 20000
                conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "RepowerVPN/1.5")
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (code !in 200..299) throw RuntimeException("HTTP $code")
                return text
            } catch (e: Throwable) {
                lastErr = e
            }
        }
        throw lastErr ?: RuntimeException("fetch failed")
    }

    // --------------------------------------------------------------- channel
    /** Public Telegram web-preview endpoints, tried in order. */
    private fun channelUrls(): List<String> = listOf(
        CHANNEL_URL,
        "https://t.me/s/repowervpn?embed=1",
        "https://t.me/s/repowervpn?embed=1&mode=tme",
        "https://telegram.me/s/repowervpn",
        "https://t.me/repowervpn?embed=1&mode=tme",
        "https://t.me/repowervpn?embed=1",
    )

    private var channelJob: Job? = null

    // national-internet hardening: rotate the messenger anti-DPI profile when a fetch round fails
    private var messengerDpiVariant = 0
    private var messengerDpiFails = 0
    private var messengerPsiphonKickAt = 0L

    /** One-way feed from the public Telegram channel (no server, no account). */
    fun fetchChannel(silent: Boolean = false) {
        if (channelJob?.isActive == true) return
        channelJob = trackJob {
            if (!silent) _channelLoading.value = true
            var fresh = false
            var first: List<ChannelMsg> = emptyList()
            try {
                // Warm up the embedded Psiphon engine in parallel with the first
                // transport round: on IP-blocked Telegram the first round can only
                // fail, and starting Psiphon here saves ~20s of waiting.
                startMessengerPsiphon()
                val html = runCatching {
                    fetchViaTransports(channelUrls(), 7_000, "messenger")
                }.getOrElse {
                    // national internet / IP-blocked Telegram: anti-DPI and direct cannot
                    // work. Start the embedded Psiphon engine (no config, no server needed)
                    // and keep trying through its local SOCKS port until a real tunnel is
                    // usable. A listening port alone is not enough: Psiphon opens the port
                    // before its first tunnel is established.
                    startMessengerPsiphon()
                    awaitMessengerPsiphon(channelUrls(), 240_000)
                }
                first = parseChannel(html)
                if (first.isNotEmpty()) {
                    // The server page is the source of truth: replace the old
                    // cache instead of merging it, otherwise messages deleted
                    // on Telegram (e.g. a pulled release post) stay forever.
                    // Older history is then re-fetched from the server below.
                    _channel.value = first
                    _channelCached.value = false
                    cacheChannel(first)
                    android.util.Log.i("Repower", "channel fetch fresh: ${first.size} msgs (cache replaced)")
                    _error.value = ""
                    fresh = true
                }
            } catch (e: Throwable) {
                android.util.Log.w("Repower", "channel fetch: " + (e.message ?: e.javaClass.simpleName))
            }
            if (!fresh) {
                // national internet: keep the last good feed on screen instead of an empty page
                val cached = loadCachedChannel()
                if (cached.isNotEmpty()) {
                    _channel.value = cached
                    _channelCached.value = true
                }
                // a raw socket error is useless on screen - the plain "no messages" text is shown
                _error.value = Str["msg_empty"]
            }
            if (!silent) _channelLoading.value = false

            // older history is fetched after the fresh feed is already visible, so a slow
            // page can never delay or break the messages that are already on screen
            if (fresh) {
                runCatching {
                    val older = olderMessages(first)
                    if (older.isNotEmpty()) {
                        val merged = mergeChannel(older, _channel.value)
                        _channel.value = merged
                        cacheChannel(merged)
                    }
                }
            }
            if (!tunnelUp() && Engine.state() != BRIDGE_STATE) LocalBridge.stop()
        }
    }

    private fun messageOrder(id: String): Long =
        id.filter { it.isDigit() }.toLongOrNull() ?: Long.MAX_VALUE

    /** Fresh messages win over cached ones with the same id, sorted oldest -> newest. */
    private fun mergeChannel(fresh: List<ChannelMsg>, cached: List<ChannelMsg>): List<ChannelMsg> {
        val map = LinkedHashMap<String, ChannelMsg>()
        cached.forEach { map[it.id] = it }
        fresh.forEach { map[it.id] = it }
        return map.values
            .sortedWith(compareBy<ChannelMsg> { messageOrder(it.id) }.thenBy { it.id })
            .takeLast(600)
    }

    /**
     * Gets [urls] through every transport that can work right now and returns the
     * first successful answer (the others are cancelled). The messenger proxy of the
     * user is tried first; if it is dead the app's own tunnel / anti-DPI / Psiphon /
     * bridge / direct paths keep the messenger working. No paid relay is used.
     */
    private suspend fun fetchViaTransports(
        urls: List<String>,
        timeoutMs: Int = 8_000,
        logTag: String? = null,
    ): String = coroutineScope {
        val started = System.currentTimeMillis()

        // the messenger proxy of the user stays first choice
        val up = userProxy()
        if (up != null) {
            var last: Throwable? = null
            // national internet: a dead proxy must not stall the feed for urls.size x timeout
            for (u in urls.take(2)) {
                try {
                    val body = httpGetVia(u, MODE_USER_PROXY, timeoutMs.coerceAtMost(4_000))
                    if (logTag != null) {
                        logEvent(logTag, "via messenger proxy - ${System.currentTimeMillis() - started} ms")
                    }
                    return@coroutineScope body
                } catch (e: Throwable) {
                    last = e
                }
            }
            if (logTag != null) logEvent(logTag, "proxy failed - ${last?.message ?: "unknown"}")
        }

        val jobs = mutableListOf<Pair<String, Deferred<String>>>()
        fun launch(label: String, block: suspend (String) -> String) {
            jobs += label to async(Dispatchers.IO) {
                var last: Throwable? = null
                // messenger endpoints are all mirrors of the same Telegram host: trying
                // two is enough to detect an IP block quickly instead of stalling for
                // urls.size x timeout before the Psiphon fallback can start.
                val tryUrls = if (logTag == "messenger") urls.take(2) else urls
                for (u in tryUrls) {
                    try {
                        return@async block(u)
                    } catch (e: Throwable) {
                        last = e
                    }
                }
                throw (last ?: IllegalStateException("$label unreachable"))
            }
        }

        val tunnel = tunnelUp()
        if (tunnel) launch("tunnel") { u -> httpGetVia(u, MODE_HTTP_PROXY, timeoutMs) }
        if (!tunnel) {
            if (ensureMessengerAntiDpi()) launch("anti-dpi") { u -> httpGetVia(u, MODE_SOCKS, timeoutMs) }
            val pp = VpnEngine.psiphonPort()
            if (psiphonPortAlive(pp)) launch("psiphon") { u -> httpGetVia(u, MODE_PSIPHON, timeoutMs) }
            if (GreenTunnel.isRunning()) {
                launch("green-tunnel") { u ->
                    ProxyClient.get(
                        ProxySpec("socks", "127.0.0.1", GreenTunnel.SOCKS_PORT, timeoutMs = timeoutMs + 1_000),
                        u,
                        timeoutMs,
                    )
                }
            }
            if (ensureBridge()) launch("bridge") { u -> httpGetVia(u, MODE_HTTP_PROXY, timeoutMs) }
        }
        launch("direct") { u -> httpGetVia(u, MODE_DIRECT, timeoutMs) }

        var lastErr: Throwable? = null
        val seen = HashSet<String>()
        while (true) {
            for ((label, d) in jobs) {
                if (label in seen || !d.isCompleted) continue
                seen += label
                val r = runCatching { d.await() }
                if (r.isSuccess) {
                    val body = r.getOrThrow()
                    messengerDpiFails = 0
                    jobs.forEach { (l, other) -> if (l != label) other.cancel() }
                    if (logTag != null) {
                        logEvent(logTag, "via $label - ${System.currentTimeMillis() - started} ms")
                    }
                    return@coroutineScope body
                }
                lastErr = r.exceptionOrNull() ?: lastErr
            }
            if (jobs.none { it.second.isActive }) break
            delay(80)
        }
        messengerDpiFails++
        throw (lastErr ?: IllegalStateException("telegram unreachable"))
    }

    /** Anti-DPI packet profiles tried one after the other. */
    private fun antiDpiVariants(): List<JSONObject> {
        val base = _opts.value
        return listOf(
            XrayConfig.antidpiOpts(base),
            XrayConfig.antidpiOpts(base.copy(fragSize = 1, fragMs = 1, splitSni = true, httpHostMix = true)),
            XrayConfig.antidpiOpts(base.copy(fragSize = 4, fragMs = 6, splitSni = false, httpHostMix = false)),
            XrayConfig.antidpiOpts(base.copy(fragSize = 2, fragMs = 0, splitSni = true, httpHostMix = false)),
            XrayConfig.antidpiOpts(base.copy(fragSize = 8, fragMs = 10, splitSni = true, httpHostMix = true)),
            XrayConfig.antidpiOpts(base.copy(fragSize = 1, fragMs = 4, splitSni = false, httpHostMix = true)),
            // national-emergency: deeper fragmentation for adaptive DPI
            XrayConfig.antidpiOpts(base.copy(fragSize = 1, fragMs = 0, splitSni = true, httpHostMix = true)).put("fragmentCount", 32),
            XrayConfig.antidpiOpts(base.copy(fragSize = 2, fragMs = 3, splitSni = true, httpHostMix = true)).put("fragmentCount", 48),
        )
    }

    private fun httpGetVia(url: String, mode: Int, timeoutMs: Int = 20_000): String {
        val u = URL(url)
        // A SOCKS proxy is ignored by HttpURLConnection - it connects straight to the
        // host. Both the messenger proxy of the user and the local anti-DPI proxy are
        // dialled by hand now, so they really carry the traffic.
        if (mode == MODE_USER_PROXY) {
            val p = userProxy() ?: throw IllegalStateException("no user proxy")
            return ProxyClient.get(userSpec(p), url, timeoutMs)
        }
        if (mode == MODE_SOCKS) {
            return ProxyClient.get(
                ProxySpec("socks", "127.0.0.1", 10811, timeoutMs = timeoutMs + 1_000),
                url,
                timeoutMs,
            )
        }
        if (mode == MODE_PSIPHON) {
            val pp = VpnEngine.psiphonPort()
            if (pp <= 0) throw IllegalStateException("psiphon not running")
            return ProxyClient.get(
                ProxySpec("socks", "127.0.0.1", pp, timeoutMs = timeoutMs + 1_000),
                url,
                timeoutMs,
            )
        }
        val conn: HttpURLConnection = when (mode) {
            MODE_HTTP_PROXY ->
                u.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))) as HttpURLConnection
            else -> u.openConnection() as HttpURLConnection
        }
        conn.connectTimeout = timeoutMs.coerceAtMost(15_000)
        conn.readTimeout = timeoutMs.coerceAtLeast(5_000)
        conn.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
        )
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        if (code !in 200..299) throw RuntimeException("HTTP $code")
        return text
    }

    // ------------------------------------------- media & downloads (repower-fixes-v9)

    private val _fileDl = MutableStateFlow<Map<String, FileDl>>(emptyMap())
    val fileDl: StateFlow<Map<String, FileDl>> = _fileDl
    private val dlJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * Bytes of a channel photo. The t.me/s preview exposes the photo itself
     * (a telesco.pe url), so it is fetched through the same anti-DPI chain as
     * the feed and cached on disk.
     */
    suspend fun channelPhoto(url: String): ByteArray = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "channel-media")
        val f = File(dir, Integer.toHexString(url.hashCode()) + ".img")
        if (f.exists() && f.length() > 0L) return@withContext f.readBytes()
        dir.mkdirs()
        val conn = mediaConnect(url)
        val b = conn.inputStream.readBytes()
        runCatching { conn.disconnect() }
        f.writeBytes(b)
        b
    }

    /**
     * Opens [url] for the messenger media: the proxy of the user first, then the
     * local anti-DPI SOCKS proxy, then the tunnel / bridge / direct connection.
     */
    private fun mediaConnect(url: String): HttpURLConnection {
        var last: Throwable? = null
        val up = userProxy()
        if (up != null) {
            try {
                // the proxy returns plain bytes - they are served through a tiny adapter
                val bytes = ProxyClient.getBytes(userSpec(up), url, 60000)
                return ByteArrayHttpConnection(bytes)
            } catch (e: Throwable) {
                last = e
                logEvent("messenger", "media via proxy failed - ${e.message ?: "unknown"}")
            }
        }
        if (tunnelUp()) {
            val modes = listOf(MODE_HTTP_PROXY, MODE_SOCKS, MODE_PSIPHON, MODE_DIRECT)
            for (mode in modes) {
                try {
                    if (mode == MODE_SOCKS && !ensureMessengerAntiDpi()) continue
                    if (mode == MODE_PSIPHON && !psiphonPortAlive(VpnEngine.psiphonPort())) continue
                    return openMedia(url, mode)
                } catch (e: Throwable) {
                    last = e
                }
            }
        } else {
            ensureMessengerAntiDpi()
            startMessengerPsiphon()
            val modes = mutableListOf<Int>()
            modes += MODE_SOCKS
            if (psiphonPortAlive(VpnEngine.psiphonPort())) modes += MODE_PSIPHON
            if (ensureBridge()) modes += MODE_HTTP_PROXY
            if (GreenTunnel.isRunning()) modes += 5
            modes += MODE_DIRECT
            for (mode in modes) {
                try {
                    return openMedia(url, mode)
                } catch (e: Throwable) {
                    last = e
                }
            }
        }
        throw (last ?: RuntimeException("media unreachable"))
    }

    /** Opens one media request through a specific local path. */
    private fun openMedia(url: String, mode: Int): HttpURLConnection {
        val u = URL(url)
        val conn: HttpURLConnection = when (mode) {
            MODE_SOCKS -> {
                val bytes = ProxyClient.getBytes(ProxySpec("socks", "127.0.0.1", 10811, timeoutMs = 60000), url, 60000)
                return ByteArrayHttpConnection(bytes)
            }
            MODE_PSIPHON -> {
                val pp = VpnEngine.psiphonPort()
                if (pp <= 0) throw IllegalStateException("psiphon not running")
                val bytes = ProxyClient.getBytes(ProxySpec("socks", "127.0.0.1", pp, timeoutMs = 60000), url, 60000)
                return ByteArrayHttpConnection(bytes)
            }
            5 -> {
                val bytes = ProxyClient.getBytes(
                    ProxySpec("socks", "127.0.0.1", GreenTunnel.SOCKS_PORT, timeoutMs = 60000),
                    url,
                    60000,
                )
                return ByteArrayHttpConnection(bytes)
            }
            MODE_HTTP_PROXY ->
                u.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))) as HttpURLConnection
            else -> u.openConnection() as HttpURLConnection
        }
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        conn.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
        )
        if (conn.responseCode !in 200..299) {
            val code = conn.responseCode
            conn.disconnect()
            throw RuntimeException("HTTP $code")
        }
        return conn
    }

    /**
     * Where a channel document really downloads from. The t.me/s preview never
     * exposes raw document bytes, so .apk posts are fetched from the official
     * GitHub release of the same app; anything else falls back to the t.me link.
     */
    private suspend fun dlSource(m: ChannelMsg): String? {
        val url = m.docUrl
        if (url.isNotBlank() && !url.startsWith("https://t.me/")) return url
        val isApk = url.endsWith(".apk", true) || m.docName.endsWith(".apk", true)
        // repower-fixes-v28: an .apk has to be a real package, so the official
        // GitHub release is tried first - the t.me preview link is only a page.
        if (isApk) {
            val rel = runCatching {
                val body = fetchViaTransports(listOf(RELEASES_API), 8_000)
                val o = JSONObject(body)
                val assets = o.optJSONArray("assets") ?: return@runCatching null
                var pick: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val n = a.optString("name", "")
                    val u = a.optString("browser_download_url", "")
                    if (u.isNotBlank() && n.endsWith(".apk", true)) {
                        if (pick == null || n.contains("universal", true)) pick = u
                    }
                }
                pick
            }.getOrNull()
            if (!rel.isNullOrBlank()) return rel
        }
        if (url.isNotBlank()) {
            val direct = runCatching { resolveTelegramFile(url) }.getOrNull()
            if (!direct.isNullOrBlank()) return direct
        }
        return null
    }    /** Telegram-style download: warning on tap, live percent, cancel, open. */
    fun startFileDownload(m: ChannelMsg) {
        // repower-fixes-v29: sources are tried one after the other and the real
        // reason of a failure is shown instead of a bare "download failed"
        if (dlJobs.containsKey(m.id)) return
        val name = m.docName.ifBlank { "file.bin" }
        dlJobs[m.id] = trackJob {
            try {
                val source = dlSource(m)
                if (source == null) {
                    // repower-fixes-v34: the public preview of a Telegram post never
                    // contains the bytes of a document - say so and keep the post link
                    _fileDl.value = _fileDl.value + (
                        m.id to FileDl(name, 0, 0, 3, Str["dl_no_source"])
                    )
                    return@trackJob
                }
                _fileDl.value = _fileDl.value + (m.id to FileDl(name, 0, 0, 1))
                val dir = File(ctx.filesDir, "downloads")
                dir.mkdirs()
                val tmp = File(dir, "$name.part")
                val conn = mediaConnect(source)
                val total = conn.contentLengthLong
                tmp.outputStream().use { out ->
                    conn.inputStream.use { inp ->
                        val buf = ByteArray(32 * 1024)
                        var done = 0L
                        var lastUi = 0L
                        var n = inp.read(buf)
                        while (n > 0 && coroutineContext.isActive) {
                            out.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 200) {
                                _fileDl.value = _fileDl.value + (m.id to FileDl(name, total, done, 1))
                                lastUi = now
                            }
                            n = inp.read(buf)
                        }
                    }
                }
                runCatching { conn.disconnect() }
                if (!coroutineContext.isActive) throw kotlinx.coroutines.CancellationException("cancelled")
                tmp.renameTo(File(dir, name))
                _fileDl.value = _fileDl.value + (m.id to FileDl(name, total, total, 2))
            } catch (e: kotlinx.coroutines.CancellationException) {
                File(File(ctx.filesDir, "downloads"), "$name.part").delete()
                _fileDl.value = _fileDl.value - m.id
            } catch (e: Throwable) {
                _fileDl.value = _fileDl.value + (
                    m.id to FileDl(
                        name,
                        _fileDl.value[m.id]?.total ?: 0L,
                        0L,
                        3,
                        e.message ?: e.javaClass.simpleName,
                    )
                )
            } finally {
                dlJobs.remove(m.id)
            }
        }
    }

    fun cancelFileDownload(id: String) { dlJobs.remove(id)?.cancel() }

    /** Opens a finished download (APK -> installer, others -> viewer). */
    fun openDownloaded(m: ChannelMsg) {
        runCatching { openDownloadedSafe(m) }
    }

    private fun openDownloadedSafe(m: ChannelMsg) {
        val name = m.docName.ifBlank { "file.bin" }
        val f = File(File(ctx.filesDir, "downloads"), name)
        if (!f.exists()) return
        runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, ctx.packageName + ".fileprovider", f,
            )
            val ext = name.substringAfterLast('.', "").lowercase()
            val type = when (ext) {
                "apk" -> "application/vnd.android.package-archive"
                "pdf" -> "application/pdf"
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "zip" -> "application/zip"
                else -> "application/octet-stream"
            }
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }
    }

    // ---------------------------------------------------------- saved messages
    /** Bookmark a message (or remove the bookmark when it is already saved). */    fun toggleSave(m: ChannelMsg) {
        val cur = _saved.value
        val next = if (cur.any { it.id == m.id }) cur.filterNot { it.id == m.id } else cur + m
        _saved.value = next
        persistSaved(next)
    }

    /** Pin / unpin a message; a pinned message always lives in Saved messages. */
    fun togglePin(m: ChannelMsg) {
        val cur = _pinned.value
        if (cur.contains(m.id)) {
            _pinned.value = cur - m.id
        } else {
            _pinned.value = cur + m.id
            if (_saved.value.none { it.id == m.id }) {
                val next = _saved.value + m
                _saved.value = next
                persistSaved(next)
            }
        }
        persistPinned(_pinned.value)
    }

    /** Forward: a copy of the message goes to Saved messages. */
    fun forwardToSaved(m: ChannelMsg) {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        val copy = m.copy(id = "f" + System.currentTimeMillis(), date = stamp)
        val next = _saved.value + copy
        _saved.value = next
        persistSaved(next)
    }

    /** Write a new note straight into Saved messages. */
    fun sendToSaved(text: String) {
        if (text.isBlank()) return
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        val msg = ChannelMsg("n" + System.currentTimeMillis(), text.trim(), stamp)
        val next = _saved.value + msg
        _saved.value = next
        persistSaved(next)
    }

    private fun persistPinned(set: Set<String>) {
        val arr = JSONArray()
        set.forEach { arr.put(it) }
        store.putJsonArray(PINNED_KEY, arr)
    }

    private fun loadPinned(): Set<String> = store.getJsonArray(PINNED_KEY)?.let { arr ->
        (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { s -> s.isNotBlank() } }.toSet()
    } ?: emptySet()

    fun removeSaved(id: String) {
        val next = _saved.value.filterNot { it.id == id }
        _saved.value = next
        persistSaved(next)
    }

        private fun persistSaved(list: List<ChannelMsg>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("t", it.text).put("d", it.date)
                    .put("p", it.photo).put("du", it.docUrl).put("dn", it.docName).put("ds", it.docSize),
            )
        }
        store.putJsonArray(SAVED_KEY, arr)
    }

        private fun loadSaved(): List<ChannelMsg> = store.getJsonArray(SAVED_KEY)?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val text = decodeEntities(o.optString("t", ""))
            if (text.isBlank() && o.optString("p", "").isBlank() && o.optString("du", "").isBlank()) null
            else ChannelMsg(
                o.optString("id", i.toString()), text, o.optString("d", ""),
                o.optString("p", ""), o.optString("du", ""), o.optString("dn", ""), o.optString("ds", ""),
            )
        }
    } ?: emptyList()

    /** xray binds its own http-in on 10809 - the local bridge must be gone before that. */
    private fun freeBridge() {
        if (Engine.state() != BRIDGE_STATE) LocalBridge.stop()
    }

    // ---------------------------------------------------------------- core update
    fun checkCoreUpdates() {
        CORE_PROTOS.forEach { updateCore(it) }
    }

    /**
     * Updates one protocol core from updates/<protocol>/manifest.json in the repo.
     * The payload is verified and applied live - no reboot. When the folder cannot be
     * reached the status becomes "not available for now".
     */
    fun updateCore(proto: String) {
        trackJob {
            _core.value = _core.value + (proto to CoreState("core_updating"))
            val state = runCatching { fetchCoreUpdate(proto) }.getOrElse { e ->
                val msg = e.message ?: ""
                if (msg.contains("404")) CoreState("core_not_available") else CoreState("core_failed")
            }
            _core.value = _core.value + (proto to state)
        }
    }

    private fun fetchCoreUpdate(proto: String): CoreState {
        val base = "$CORE_BASE/$proto"
        val manifest = JSONObject(String(httpBytes("$base/manifest.json"), Charsets.UTF_8))
        val version = manifest.optInt("version", 0)
        val file = manifest.optString("file", "")
        if (file.isBlank()) return CoreState("core_not_available")
        val have = store.getInt("core_ver_$proto", 0)
        if (version in 1..have) return CoreState("core_up_to_date", have)

        val bytes = httpBytes("$base/$file")
        val sha = manifest.optString("sha256", "")
        if (sha.isNotBlank()) {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.joinToString("") { "%02x".format(it) }
            if (!hex.equals(sha, ignoreCase = true)) throw RuntimeException("sha256 mismatch")
        }

        val dir = File(ctx.filesDir, "core-updates/$proto")
        if (!dir.exists()) dir.mkdirs()
        val out = File(dir, file.substringAfterLast('/'))
        out.writeBytes(bytes)

        // live upgrade: configs in the payload are merged into the server list right away
        runCatching {
            val list = LinkParser.parseMany(String(bytes, Charsets.UTF_8))
                .map { it.copy(src = "core:$proto") }
            if (list.isNotEmpty()) {
                _servers.value = mergeServers(_servers.value, list)
                persistServers()
            }
        }

        store.putInt("core_ver_$proto", version)
        return CoreState("core_updated", version)
    }

    /** Raw bytes over the tunnel when it is up, otherwise direct. */
    private fun httpBytes(url: String): ByteArray {
        val modes = if (tunnelUp()) listOf(MODE_HTTP_PROXY, MODE_DIRECT) else listOf(MODE_DIRECT, MODE_HTTP_PROXY)
        var last: Throwable? = null
        var httpErr: Throwable? = null
        for (mode in modes) {
            try {
                val u = URL(url)
                val conn: HttpURLConnection = when (mode) {
                    MODE_HTTP_PROXY ->
                        u.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))) as HttpURLConnection
                    MODE_SOCKS ->
                        u.openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 10811))) as HttpURLConnection
                    else -> u.openConnection() as HttpURLConnection
                }
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "RepowerVPN/1.5")
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    throw RuntimeException("HTTP $code")
                }
                val bytes = conn.inputStream.readBytes()
                conn.disconnect()
                return bytes
            } catch (e: Throwable) {
                last = e
                if ((e.message ?: "").startsWith("HTTP 4")) httpErr = e
            }
        }
        throw (httpErr ?: last ?: RuntimeException("download failed"))
    }

    /** Label of the tunnel that is really up - Fenix puts the country in it. */
    /** The Fenix engine class is looked up once - it was re-resolved on every poll. */
    private var fenixEngineCls: Class<*>? = null

    private fun fenixEngine(): Class<*>? {
        var c = fenixEngineCls
        if (c == null) {
            c = runCatching { Class.forName("io.repower.FenixEngine") }.getOrNull()
            fenixEngineCls = c
        }
        return c
    }

    private fun readActiveLabel(): String = runCatching {
        val c = fenixEngine() ?: return@runCatching ""
        val cfg = c.getDeclaredField("activeConfigJson").apply { isAccessible = true }.get(null) as? String
        if (cfg.isNullOrBlank()) return@runCatching ""
        (c.getDeclaredField("activeLabel").apply { isAccessible = true }.get(null) as? String) ?: ""
    }.getOrDefault("")

        private fun cacheChannel(list: List<ChannelMsg>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("t", it.text).put("d", it.date)
                    .put("p", it.photo).put("du", it.docUrl).put("dn", it.docName).put("ds", it.docSize),
            )
        }
        store.putJsonArray(CHANNEL_CACHE, arr)
    }

        private fun loadCachedChannel(): List<ChannelMsg> = store.getJsonArray(CHANNEL_CACHE)?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val text = decodeEntities(o.optString("t", ""))
            if (text.isBlank() && o.optString("p", "").isBlank() && o.optString("du", "").isBlank()) null
            else ChannelMsg(
                o.optString("id", i.toString()), text, o.optString("d", ""),
                o.optString("p", ""), o.optString("du", ""), o.optString("dn", ""), o.optString("ds", ""),
            )
        }
    } ?: emptyList()

    /** Anti-DPI path for the fetcher when no tunnel is up. */
    private fun ensureBridge(): Boolean {
        if (LocalBridge.isRunning()) return true
        if (!VpnEngine.antiDpiRunning()) {
            VpnEngine.startAntiDpi(XrayConfig.antidpiOpts(_opts.value).toString())
        }
        return LocalBridge.start()
    }

    /**
     * The messenger owns exactly one anti-DPI instance. It is started once and then left
     * alone, so no running tunnel, bridge or Fenix path is ever reconfigured.
     */
    private fun ensureMessengerAntiDpi(): Boolean {
        if (tunnelUp() || Engine.state() == BRIDGE_STATE) return false
        if (VpnEngine.antiDpiRunning()) {
            // national internet: DPI adapts to a profile - after a failed fetch round the
            // messenger rotates to the next packet profile instead of dying with the old one.
            // The bridge shares this proxy, so it is never reconfigured while it runs.
            if (messengerDpiFails > 0 && !LocalBridge.isRunning()) {
                val variants = antiDpiVariants()
                messengerDpiVariant = (messengerDpiVariant + 1) % variants.size
                VpnEngine.startAntiDpi(variants[messengerDpiVariant].toString())
                messengerDpiFails = 0
                logEvent("messenger", "anti-dpi profile rotated -> #$messengerDpiVariant")
            }
            return true
        }
        val o = _opts.value.copy(fragSize = 1, fragMs = 1, splitSni = true, httpHostMix = true)
        VpnEngine.startAntiDpi(XrayConfig.antidpiOpts(o).toString())
        return VpnEngine.antiDpiRunning()
    }

    /**
     * National-internet fallback for the messenger: when anti-DPI/direct fails,
     * start Psiphon once (its servers are embedded in the app, so no config or
     * server is required). The fetch loop then picks it up through its SOCKS port.
     */
    private fun startMessengerPsiphon() {
        if (tunnelUp() || Engine.state() == BRIDGE_STATE) return
        if (psiphonPortAlive(VpnEngine.psiphonPort())) return
        val now = System.currentTimeMillis()
        if (now - messengerPsiphonKickAt < 120_000) return
        messengerPsiphonKickAt = now
        logEvent("messenger", "starting Psiphon fallback")
        runCatching { VpnEngine.psiphon(true) }
            .onFailure { logEvent("messenger", "Psiphon start failed - ${it.message ?: "unknown"}") }
    }

    /**
     * Waits until the embedded Psiphon process really carries an HTTPS request,
     * not merely opens its local SOCKS port. Returns the first successful body.
     */
    private suspend fun awaitMessengerPsiphon(urls: List<String>, budgetMs: Long): String {
        val started = System.currentTimeMillis()
        val deadline = started + budgetMs
        var last: Throwable? = null
        var nextNotice = 0L
        var lastAlive = started
        var lastRestart = started
        var lastFailLog = 0L
        var lastFailMsg = ""
        while (System.currentTimeMillis() < deadline) {
            val now = System.currentTimeMillis()
            val pp = VpnEngine.psiphonPort()
            val alive = pp > 0 && psiphonPortAlive(pp)
            if (alive) {
                lastAlive = now
                for (u in urls.take(2)) {
                    try {
                        val body = httpGetVia(u, MODE_PSIPHON, 8_000)
                        logEvent("messenger", "via psiphon fallback")
                        android.util.Log.i("Repower", "channel fetch via psiphon OK (port $pp, ${body.length} chars)")
                        return body
                    } catch (e: Throwable) {
                        last = e
                        val msg = e.message ?: e.javaClass.simpleName
                        // handshake failures repeat every 2s while the tunnel is
                        // connecting - log only on change or every 10s
                        if (msg != lastFailMsg || now - lastFailLog >= 10_000) {
                            lastFailMsg = msg
                            lastFailLog = now
                            android.util.Log.w("Repower", "psiphon attempt failed on $pp: $msg")
                        }
                    }
                }
            } else if (now - lastAlive > 25_000 && now - lastRestart > 25_000) {
                // the Psiphon process died or never opened its port: restart it
                lastRestart = now
                lastAlive = now
                android.util.Log.w("Repower", "Psiphon port is not alive; restarting engine")
                runCatching { VpnEngine.psiphon(true) }
            }
            if (now >= nextNotice) {
                nextNotice = now + 15_000
                logEvent("messenger", "waiting for Psiphon tunnel")
            }
            delay(2_000)
        }
        throw (last ?: IllegalStateException("psiphon unreachable"))
    }

    /** Text currently in the clipboard (paste button of the subscriptions form). */
    fun clipboardText(): String = runCatching {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
    }.getOrDefault("")

    /**
     * Decodes the HTML entities of the Telegram web preview.
     * "!" arrives as &#33; - without this it is printed raw and shows up as "#33&" in RTL.
     */
    private fun decodeEntities(input: String): String {
        var s = input
        repeat(2) {
            s = s
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace(entityRe) { m ->
                    val num = m.groupValues[1]
                    if (num.isEmpty()) return@replace m.value
                    val code = m.groupValues[2].toIntOrNull(if (num == "#x") 16 else 10) ?: 0
                    if (code in 1..0x10FFFF) String(Character.toChars(code)) else ""
                }
        }
        return s.replace(leftoverRe, "").trim()
    }

    /** Direct links of a message: files (zip / rar / apk / svg) and pictures. */
    private val fileRe = Regex(
        "https?://[^\\s\"'<>]+\\.(?:zip|rar|apk|svg|jpg|jpeg|png|webp|gif)(?:\\?[^\\s\"'<>]*)?",
        RegexOption.IGNORE_CASE,
    )

    /** Telegram serves its pictures through a CDN path. */
    private val cdnRe = Regex("https?://[^\"'\\s<>]+/file/[^\"'\\s<>]+", RegexOption.IGNORE_CASE)
    private val photoUrlRe = Regex("(?:url\\('?|src=\")([^\"')]+)")
    private val tmeLinkRe = Regex("https?://t\\.me/[^\"'\\s<>]+")

    private fun filesOf(block: String, text: String): List<String> {
        val out = LinkedHashSet<String>()
        fileRe.findAll(block).forEach { out.add(it.value) }
        fileRe.findAll(text).forEach { out.add(it.value) }
        tagUrls(block, "tgme_widget_message_photo") { photoUrlRe.find(it)?.groupValues?.get(1) }
            .forEach { u -> if (u.startsWith("http")) out.add(u) }
        tagUrls(block, "tgme_widget_message_document") { tmeLinkRe.find(it)?.value }
            .forEach { u -> out.add(u) }
        return out.toList()
    }

    /** Every tag that contains [marker], handed to [pick] to pull a link out of it. */
    private fun tagUrls(block: String, marker: String, pick: (String) -> String?): List<String> {
        val out = LinkedHashSet<String>()
        var i = block.indexOf(marker)
        while (i >= 0) {
            var end = block.indexOf('>', i)
            if (end < 0) end = block.length
            pick(block.substring(i, end))?.let { out.add(it) }
            i = block.indexOf(marker, end)
        }
        return out.toList()
    }

    /** Streams one channel file through tunnel -> messenger anti-DPI -> direct. */
    private fun fileBytes(url: String): ByteArray {
        // the messenger proxy of the user is exclusive for the messenger files too
        val up = userProxy()
        if (up != null) {
            // national internet: a dead user proxy must not kill the download - fall through
            runCatching { return ProxyClient.getBytes(userSpec(up), url, 60000) }
                .onFailure { logEvent("messenger", "file via proxy failed - ${it.message ?: "unknown"}") }
        }
        ensureMessengerAntiDpi()
        // the local anti-DPI proxy is a real SOCKS5 server - it is dialled by hand
        runCatching { return ProxyClient.getBytes(ProxySpec("socks", "127.0.0.1", 10811), url, 60000) }
        val modes = if (tunnelUp()) listOf(MODE_HTTP_PROXY, MODE_DIRECT) else listOf(MODE_DIRECT)
        var last: Throwable? = null
        for (mode in modes) {
            try {
                val proxy = when (mode) {
                    MODE_HTTP_PROXY -> Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 10809))
                    else -> Proxy.NO_PROXY
                }
                val conn = (URL(url).openConnection(proxy) as HttpURLConnection).apply {
                    connectTimeout = 20000
                    readTimeout = 60000
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
                    )
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    throw RuntimeException("HTTP $code")
                }
                val bytes = conn.inputStream.readBytes()
                conn.disconnect()
                return bytes
            } catch (e: Throwable) {
                last = e
            }
        }
        throw (last ?: RuntimeException("download failed"))
    }

    /** Telegram documents have no direct link in the public preview - the embed page has. */
    private fun resolveTelegramFile(msgUrl: String): String? {
        val sep = if (msgUrl.contains("?")) "&" else "?"
        // the messenger proxy of the user is used for the document lookup as well
        if (userProxy() != null) {
            val viaProxy = runCatching {
                httpGetVia(msgUrl + sep + "embed=1&mode=tme", MODE_USER_PROXY)
            }.getOrNull()
            if (viaProxy != null) return fileRe.find(viaProxy)?.value ?: cdnRe.find(viaProxy)?.value
        }
        val page = runCatching { httpGetVia(msgUrl + sep + "embed=1&mode=tme", MODE_SOCKS) }
            .getOrElse {
                runCatching { httpGetVia(msgUrl + sep + "embed=1&mode=tme", MODE_DIRECT) }.getOrNull()
            } ?: return null
        return fileRe.find(page)?.value ?: cdnRe.find(page)?.value
    }

    /** Picture bytes for the messenger bubble. */
    suspend fun imageBytes(url: String): ByteArray = withContext(Dispatchers.IO) { fileBytes(url) }

    /** Downloads one channel file and reports where it landed. */
    fun downloadFile(url: String) {
        trackJob {
            _toast.value = Str["file_downloading"]
            runCatching {
                val real = if (url.contains("t.me/")) {
                    resolveTelegramFile(url) ?: throw RuntimeException(Str["file_not_found"])
                } else url
                val name = real.substringAfterLast('/').substringBefore('?').ifBlank { "file.bin" }
                val bytes = fileBytes(real)
                val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "repower-files")
                if (!dir.exists()) dir.mkdirs()
                val out = File(dir, name)
                out.writeBytes(bytes)
                _toast.value = "${Str["file_saved"]} ${out.absolutePath}"
            }.onFailure { _toast.value = "${Str["error_prefix"]}: ${it.message ?: ""}" }
        }
    }

        // repower-fixes-v9: photos and documents of the post itself are parsed; the
    // avatar of a tagged channel (tgme_widget_message_user_photo) and link
    // previews are deliberately NOT parsed, so they can never show up.
    /** Telegram shows only the newest page in the public preview - walk back with ?before=. */
    private suspend fun olderMessages(current: List<ChannelMsg>): List<ChannelMsg> {
        val out = mutableListOf<ChannelMsg>()
        var oldest = current.mapNotNull { it.id.removePrefix("p").toIntOrNull() }.minOrNull() ?: return out
        val seen = current.map { it.id }.toMutableSet()
        repeat(3) {
            val page = runCatching {
                fetchViaTransports(listOf("https://t.me/s/repowervpn?before=$oldest"), 7_000, "messenger")
            }.getOrNull() ?: return out
            val parsed = parseChannel(page).filter { seen.add(it.id) }
            if (parsed.isEmpty()) return out
            out.addAll(parsed)
            val next = parsed.mapNotNull { it.id.removePrefix("p").toIntOrNull() }.minOrNull() ?: return out
            if (next >= oldest) return out
            oldest = next
        }
        return out
    }

    /** Telegram shows only the newest page in the public preview - walk back with ?before=. */

    // repower-fixes-v10: photos and documents of the post itself are parsed; the
    // avatar of a tagged channel (tgme_widget_message_user_photo) and link
    // previews are deliberately NOT parsed, so they can never show up.
    // repower-fixes-v10: only the media of the post itself is parsed.
    // The avatar of a tagged channel (tgme_widget_message_user_photo), the reply
    // thumbnail and the link preview are cut away before the photo is searched,
    // so a tagged @channel can never make its own picture appear in a message.
    private fun parseChannel(html: String): List<ChannelMsg> {
        val out = mutableListOf<ChannelMsg>()
        val blocks = html.split("tgme_widget_message_wrap").drop(1)
        val textRe = Regex("<div class=\"tgme_widget_message_text[^\"]*\"[^>]*>(.*?)</div>", RegexOption.DOT_MATCHES_ALL)
        val dateRe = Regex("datetime=\"([^\"]+)\"")
        val postRe = Regex("data-post=\"[^\"]*/(\\d+)\"")
        val photoRe = Regex("tgme_widget_message_photo_wrap[^>]*background-image:url\\('([^']+)'\\)", RegexOption.DOT_MATCHES_ALL)
        val docRe = Regex(
            "tgme_widget_message_document_wrap\"[^>]*href=\"([^\"]+)\".*?tgme_widget_message_document_title[^\"]*\"[^>]*>([^<]+)</div>.*?tgme_widget_message_document_extra[^\"]*\"[^>]*>([^<]+)</div>",
            RegexOption.DOT_MATCHES_ALL,
        )
        val videoRe = Regex("<video[^>]*(?:src|data-src)=\"([^\"]+)\"", RegexOption.DOT_MATCHES_ALL)
        val tagRe = Regex("<[^>]+>")
        for (b in blocks) {
            // repower-fixes-v27: start at the bubble - the avatar
            // (tgme_widget_message_user_photo) comes BEFORE the photo / document,
            // so cutting at it removed every picture and file of the post.
            val own = b.substringAfter("tgme_widget_message_bubble")
                .substringBefore("tgme_widget_message_link_preview")
                .substringBefore("tgme_widget_message_reply")
            val raw = textRe.find(b)?.groupValues?.get(1) ?: ""
            val clean = decodeEntities(
                raw
                    .replace("<br/>", "\n")
                    .replace("<br>", "\n")
                    .replace(tagRe, ""),
            )
            val date = dateRe.find(b)?.groupValues?.get(1) ?: ""
            val photo = photoRe.find(own)?.let { decodeEntities(it.groupValues[1]) } ?: ""
            // repower-fixes-v19: a video of the post itself
            val video = videoRe.find(own)?.let { decodeEntities(it.groupValues[1]) } ?: ""
            val doc = docRe.find(own)
            if (clean.isBlank() && photo.isBlank() && video.isBlank() && doc == null) continue
            val id = postRe.find(b)?.groupValues?.get(1) ?: (date + clean.hashCode()).toString()
            out.add(
                ChannelMsg(
                    id,
                    clean,
                    date,
                    photo,
                    doc?.let { decodeEntities(it.groupValues[1]) } ?: video,
                    doc?.let { decodeEntities(it.groupValues[2]) }
                        ?: video.substringAfterLast('/').substringBefore('?').ifBlank { "video.mp4" },
                    doc?.let { decodeEntities(it.groupValues[3]) } ?: "",
                ),
            )
        }
        return out
    }

    // -------------------------------------------- 1.9 self-driving features
    private fun isServerBackedProto(proto: String): Boolean =
        proto == Protocols.VLESS || proto == Protocols.VMESS || proto == Protocols.TROJAN ||
            proto == Protocols.SS || proto == Protocols.SOCKS || proto == Protocols.HTTP

    private suspend fun refreshMemoryInternal() {
        val net = withContext(Dispatchers.IO) {
            runCatching { NetworkMemory.current(ctx) }.getOrNull()
        }
        val list = withContext(Dispatchers.IO) {
            runCatching { NetworkMemory.profiles(ctx) }.getOrDefault(emptyList())
        }
        withContext(Dispatchers.Main) {
            _memoryCurrent.value = net
            _memoryProfiles.value = list
        }
    }

    fun refreshNetworkMemory() {
        viewModelScope.launch { runCatching { refreshMemoryInternal() } }
    }

    fun setNetworkMemoryAuto(on: Boolean) {
        _memoryAuto.value = on
        NetworkMemory.setAutoApply(ctx, on)
        logEvent("memory", "auto apply " + if (on) "on" else "off")
    }

    fun clearNetworkMemory() {
        NetworkMemory.clear(ctx)
        _memoryProfiles.value = emptyList()
        say(Str["nm_cleared"])
    }

    fun deleteNetworkMemory(key: String) {
        NetworkMemory.remove(ctx, key)
        _memoryProfiles.value = NetworkMemory.profiles(ctx)
    }

    /** A tunnel came up: remember protocol, server, anti-DPI options, MTU and clean IP. */
    private fun rememberSuccessForCurrent(proto: String) {
        if (proto.isBlank()) return
        val cur = _current.value
        val sid = if (isServerBackedProto(proto)) cur?.id.orEmpty() else ""
        val sname = when {
            proto == "argo" -> _argo.value.remark.ifBlank { "Argo" }
            isServerBackedProto(proto) -> cur?.name.orEmpty()
            else -> ""
        }
        val cleanIp = if (proto == "argo") _argo.value.cleanIp else ""
        val opts = _opts.value
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val net = NetworkMemory.current(ctx)
                val p = NetworkMemory.recordSuccess(ctx, net, proto, sid, sname, opts, cleanIp)
                val list = NetworkMemory.profiles(ctx)
                withContext(Dispatchers.Main) {
                    _memoryCurrent.value = net
                    _memoryProfiles.value = list
                }
                logEvent("memory", "saved ${net.label}: $proto (${p.successCount}x)")
            }
        }
    }

    private fun rememberFailureForCurrent(proto: String) {
        if (proto.isBlank()) return
        val sid = if (isServerBackedProto(proto)) _current.value?.id.orEmpty() else ""
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val net = NetworkMemory.current(ctx)
                val p = NetworkMemory.recordFailure(ctx, net, proto, sid)
                val list = NetworkMemory.profiles(ctx)
                withContext(Dispatchers.Main) {
                    _memoryCurrent.value = net
                    _memoryProfiles.value = list
                }
                if (p != null) logEvent("memory", "failed ${net.label}: $proto (${p.failCount})")
            }
        }
    }

    private fun applyMemoryParams(p: NetworkMemory.Profile) {
        setOpts(p.toOptions(_opts.value))
        if (p.proto == "argo" && p.cleanIp.isNotBlank()) {
            saveArgo(_argo.value.copy(cleanIp = p.cleanIp))
        }
    }

    /** Re-applies a remembered route; with [connect] = true it also starts the connection. */
    private fun applyRememberedProfile(p: NetworkMemory.Profile, connect: Boolean): Boolean {
        val proto = p.proto
        if (proto.isBlank()) return false
        var srv: ServerConfig? = null
        if (isServerBackedProto(proto)) {
            srv = if (p.serverId.isNotBlank()) {
                _servers.value.firstOrNull { it.id == p.serverId && it.proto == proto }
            } else null
            if (srv == null && p.serverName.isNotBlank()) {
                srv = _servers.value.firstOrNull { it.proto == proto && it.name == p.serverName }
            }
            if (srv == null && connect) return false
        }
        applyMemoryParams(p)
        if (proto == "argo" && !_argo.value.valid) return false
        if (!connect) return true
        when {
            proto == "argo" -> connectArgo()
            srv != null -> {
                selectServer(srv)
                connectServer(srv)
            }
            else -> connectProto(proto)
        }
        logEvent("memory", "applied ${p.label}: $proto")
        return true
    }

    fun applyNetworkMemory(key: String) {
        val p = _memoryProfiles.value.firstOrNull { it.key == key } ?: NetworkMemory.get(ctx, key) ?: return
        val ok = applyRememberedProfile(p, connect = true)
        say(if (ok) "${Str["nm_applied"]}: ${p.label}" else Str["nm_missing_route"])
    }

    // ---------------------------------------------------------- config doctor
    fun doctorDiagnose(cfg: ServerConfig? = null, deep: Boolean = true) {
        if (_doctor.value.running || _doctor.value.testing.isNotBlank()) return
        val target = cfg ?: _current.value ?: _servers.value.firstOrNull()
        if (target == null) {
            _doctor.value = DoctorState(message = Str["doctor_no_config"])
            say(Str["doctor_no_config"])
            return
        }
        _doctor.value = DoctorState(target = target, running = true, deep = deep)
        trackJob {
            val opts = _opts.value
            val rep = runCatching { ConfigDoctor.diagnose(target, opts, deep) }.getOrElse { e ->
                ConfigDoctor.Report(
                    target.id, target.name, "local", false,
                    listOf(ConfigDoctor.Step("fields", ConfigDoctor.Status.FAIL, e.message ?: "error")),
                    emptyList(),
                )
            }
            withContext(Dispatchers.Main) {
                _doctor.value = _doctor.value.copy(report = rep, running = false)
            }
        }
    }

    fun doctorTestFix(fix: ConfigDoctor.Fix, deep: Boolean = true) {
        val st = _doctor.value
        val target = st.target ?: return
        if (st.testing.isNotBlank()) return
        _doctor.value = st.copy(testing = fix.id, message = "")
        trackJob {
            val res = runCatching { ConfigDoctor.testFix(target, fix, _opts.value, deep) }.getOrElse { e ->
                ConfigDoctor.FixResult(fix, false, e.message ?: "error")
            }
            withContext(Dispatchers.Main) {
                val cur = _doctor.value
                _doctor.value = cur.copy(testing = "", fixResults = cur.fixResults + (fix.id to res))
            }
        }
    }

    /** Applies one repair to the live server list / anti-DPI options (never to a copy). */
    fun doctorApplyFix(fix: ConfigDoctor.Fix) {
        val st = _doctor.value
        val target = st.target ?: return
        if (fix.enableFragment) setOpts(ConfigDoctor.fragmentOpts(_opts.value))
        val currentCfg = _servers.value.firstOrNull { it.id == target.id } ?: target
        val patched = ConfigDoctor.applyFix(currentCfg, fix)
        if (patched != currentCfg || _servers.value.none { it.id == patched.id }) {
            _servers.value = if (_servers.value.any { it.id == patched.id }) {
                _servers.value.map { if (it.id == patched.id) patched else it }
            } else _servers.value + patched
            persistServers()
            if (_current.value?.id == patched.id) selectServer(patched)
        } else if (patched != target) {
            _doctor.value = _doctor.value.copy(target = patched)
        }
        _doctor.value = _doctor.value.copy(
            target = patched,
            report = _doctor.value.report?.copy(serverName = patched.name),
            message = Str["doctor_applied"],
        )
        logEvent("doctor", "applied ${fix.id} on ${patched.name.ifBlank { patched.host }}")
        say(Str["doctor_applied"])
    }

    fun doctorConnect() {
        val t = _doctor.value.target ?: return
        val cfg = _servers.value.firstOrNull { it.id == t.id } ?: t
        selectServer(cfg)
        connectServer(cfg)
    }

    /** Tests every proposed repair end-to-end and applies the fastest verified one. */
    fun doctorApplyHealthiest() {
        val st = _doctor.value
        val target = st.target ?: return
        val fixes = st.report?.fixes.orEmpty()
        if (st.running || st.testing.isNotBlank()) return
        if (fixes.isEmpty()) {
            say(Str["doctor_no_fixes"])
            return
        }
        _doctor.value = st.copy(testing = "__all__", message = Str["doctor_testing_all"])
        trackJob {
            val results = LinkedHashMap<String, ConfigDoctor.FixResult>()
            val opts = _opts.value
            for (f in fixes) {
                val r = runCatching { ConfigDoctor.testFix(target, f, opts, true) }.getOrElse { e ->
                    ConfigDoctor.FixResult(f, false, e.message ?: "error")
                }
                results[f.id] = r
                withContext(Dispatchers.Main) {
                    _doctor.value = _doctor.value.copy(fixResults = _doctor.value.fixResults + (f.id to r))
                }
            }
            val best = results.values
                .filter { it.ok }
                .sortedWith(
                    compareBy<ConfigDoctor.FixResult> { if (it.via == "e2e") 0 else 1 }
                        .thenBy { if (it.latencyMs > 0) it.latencyMs else Long.MAX_VALUE },
                )
                .firstOrNull()
            withContext(Dispatchers.Main) {
                _doctor.value = _doctor.value.copy(testing = "", fixResults = results)
                if (best != null) {
                    doctorApplyFix(best.fix)
                    _doctor.value = _doctor.value.copy(
                        message = "${Str["doctor_best_applied"]}: ${best.detail}",
                    )
                    say("${Str["doctor_best_applied"]}: ${best.detail}")
                } else {
                    _doctor.value = _doctor.value.copy(message = Str["doctor_no_working_fix"])
                    say(Str["doctor_no_working_fix"])
                }
            }
        }
    }

    // ------------------------------------------------------------ trust center
    fun runTrustCenter() {
        if (_trust.value.running || _trust.value.fixing.isNotBlank()) return
        _trust.value = _trust.value.copy(running = true)
        trackJob {
            // Small settle window: an Always-on VPN launch may still be handing the
            // tunnel over right as the user lands on Trust Center / returns from settings.
            if (_state.value != VpnState.CONNECTED && !tunnelUp()) {
                val alwaysOnUs = runCatching {
                    io.repower.vpn.core.AlwaysOnVpn.read(ctx).forUs
                }.getOrDefault(false)
                val waitMs = if (alwaysOnUs) 9000L else 500L
                var w = 0L
                while (w < waitMs && _state.value != VpnState.CONNECTED && !tunnelUp()) {
                    // Keep waiting only while a hands-off Always-on launch is progressing.
                    if (w >= 800L) {
                        val raw = Engine.state()
                        if (raw != "connecting" && raw != "checking") break
                    }
                    delay(300)
                    w += 300
                }
            }
            val connected = _state.value == VpnState.CONNECTED || tunnelUp()
            val rep = runCatching { TrustCenter.run(ctx, connected) }.getOrNull()
            withContext(Dispatchers.Main) {
                _trust.value = _trust.value.copy(
                    report = rep ?: _trust.value.report,
                    running = false,
                )
                if (rep == null) say(Str["trust_failed"])
            }
        }
    }

    /**
     * Guided remediation for a Trust Center step: reconnect the active route (or clear
     * bypassed apps for a WebRTC/UDP leak), wait for the tunnel, then re-run the real
     * checks so the score and remaining steps update automatically.
     * The Kill Switch step opens Android VPN settings in the UI and re-checks on resume.
     */
    fun trustApplyStep(id: String) {
        if (id == "kill_switch") return
        if (_trust.value.running || _trust.value.fixing.isNotBlank()) return
        // gate() asks for VPN permission on the main thread only when actually needed.
        gate { startTrustStep(id) }
    }

    private fun startTrustStep(id: String) {
        if (_trust.value.running || _trust.value.fixing.isNotBlank()) return
        if (id == "webrtc" && _bypass.value.isNotEmpty()) {
            // Apps outside the tunnel can leak UDP/WebRTC; the guided fix removes them.
            _bypass.value = emptySet()
            Engine.setBypass("")
            say(Str["trust_bypass_cleared"])
        }
        trustFixJob?.cancel()
        _trust.value = _trust.value.copy(fixing = id, running = false)
        reconnectForTrust()
        trustFixJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                var waited = 0
                while (waited < 30_000) {
                    if (tunnelUp()) break
                    val raw = Engine.state()
                    if (raw.startsWith("error") || _freePrompt.value != null) break
                    delay(400)
                    waited += 400
                }
                if (tunnelUp()) delay(900)
                val connected = tunnelUp()
                val rep = runCatching { TrustCenter.run(ctx, connected) }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (_trust.value.fixing == id) {
                        _trust.value = _trust.value.copy(
                            report = rep ?: _trust.value.report,
                            running = false,
                            fixing = "",
                        )
                    }
                    if (rep == null) say(Str["trust_failed"])
                }
            } finally {
                viewModelScope.launch(Dispatchers.Main) {
                    if (_trust.value.fixing == id) _trust.value = _trust.value.copy(fixing = "")
                }
            }
        }
    }

    private fun reconnectForTrust() {
        when {
            _activeProto.value == "argo" && _argo.value.valid -> connectArgo()
            _activeProto.value == Protocols.PSIPHON -> connectPsiphon()
            _activeProto.value == Protocols.WARP -> connectWarp()
            _activeProto.value == Protocols.ANTIDPI -> connectAntiDpi()
            _activeProto.value == "greentunnel" -> connectGreenTunnel()
            _activeProto.value == "fenix" -> connectFenix()
            _current.value != null -> connectServer(_current.value!!)
            else -> smartConnect()
        }
    }

    // -------------------------------------------------------------- settings
    /** "light" | "dark" | "auto" (follows the system). */
    fun setThemeMode(mode: String) {
        _themeMode.value = mode
        store.putString("theme_mode", mode)
    }

    fun setLang(code: String) {
        Str.setLang(ctx, code)
        _lang.value = code
        _firstRun.value = false
    }

    fun setOpts(o: XrayOptions) {
        _opts.value = o
        store.putInt("opt_mtu", o.mtu)
        store.putString("opt_route", o.route)
        store.putBool("opt_ads", o.ads)
        store.putBool("opt_frag", o.fragTunnel)
        store.putInt("opt_frag_size", o.fragSize)
        store.putInt("opt_frag_ms", o.fragMs)
        store.putString("opt_profile", o.profile)
        store.putBool("opt_split_sni", o.splitSni)
        store.putBool("opt_http_mix", o.httpHostMix)
        store.putBool("opt_block_quic", o.blockQuic)
    }

    fun setAutoReconnect(on: Boolean) {
        _autoReconnect.value = on
        store.putBool("auto_reconnect", on)
    }

    fun setNavAnim(on: Boolean) {
        _navAnim.value = on
        store.putBool("nav_anim", on)
    }

    fun setBypass(pkgs: Set<String>) {
        _bypass.value = pkgs
        Engine.setBypass(pkgs.joinToString(","))
    }

    /** Installed launchable apps, sorted by name. */
    fun installedApps(): List<Pair<String, String>> = runCatching {
        val pm: PackageManager = ctx.packageManager
        pm.getInstalledApplications(0)
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { it.packageName to (pm.getApplicationLabel(it).toString()) }
            .sortedBy { it.second.lowercase() }
    }.getOrDefault(emptyList())

    // ------------------------------------------------------------ backup etc.
    fun backupToClipboard(): Boolean = runCatching {
        val root = JSONObject()
        root.put("servers", JSONArray(_servers.value.map { Store.serverToJson(it) }))
        root.put("subs", JSONArray().apply { _subs.value.forEach { put(JSONObject().put("u", it.first).put("n", it.second)) } })
        root.put("argo", _argo.value.toJson())
        root.put("opts", JSONObject()
            .put("mtu", _opts.value.mtu)
            .put("route", _opts.value.route)
            .put("ads", _opts.value.ads)
            .put("frag", _opts.value.fragTunnel))
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("repower-backup", root.toString()))
        true
    }.getOrDefault(false)

    fun restoreFromClipboard(): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: return false
        val root = JSONObject(text)
        val arr = root.optJSONArray("servers") ?: return false
        val list = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { runCatching { Store.jsonToServer(it) }.getOrNull() }
        }
        _servers.value = list
        persistServers()
        root.optJSONArray("subs")?.let { s ->
            val subs = (0 until s.length()).mapNotNull { i ->
                val o = s.optJSONObject(i) ?: return@mapNotNull null
                val u = o.optString("u", "")
                if (u.isBlank()) null else u to o.optString("n", "")
            }
            _subs.value = subs
            store.saveSubs(subs)
        }
        root.optJSONObject("argo")?.let { saveArgo(Argo.Cfg.fromJson(it)) }
        _current.value = _servers.value.firstOrNull()
        true
    }.getOrDefault(false)

    fun rollbackToLastGood(): Boolean {
        if (!io.repower.vpn.core.ConfigRollback.hasSnapshot(ctx)) {
            say(Str["rollback_none"])
            return false
        }
        val goodArgo = io.repower.vpn.core.ConfigRollback.lastGoodArgoJson(ctx)
        if (!goodArgo.isNullOrBlank()) {
            runCatching {
                val cfg = Argo.Cfg.fromJson(org.json.JSONObject(goodArgo))
                saveArgo(cfg)
            }
        }
        val goodIp = io.repower.vpn.core.ConfigRollback.lastGoodCleanIp(ctx)
        if (goodIp.isNotBlank()) {
            applyCleanIpToCdn(goodIp)
        }
        val goodProto = io.repower.vpn.core.ConfigRollback.lastGoodProto(ctx)
        val goodId = io.repower.vpn.core.ConfigRollback.lastGoodServerId(ctx)
        val goodSrv = goodId?.let { id -> _servers.value.firstOrNull { it.id == id } }
        say(Str["rollback_done"])
        when {
            goodProto == "argo" -> connectArgo()
            goodSrv != null -> { selectServer(goodSrv); connectServer(goodSrv) }
        }
        return true
    }

    fun clearData() {
        trustFixJob?.cancel()
        trustFixJob = null
        store.clear()
        _servers.value = emptyList()
        _subs.value = emptyList()
        _current.value = null
        _pings.value = emptyMap()
        _argo.value = Argo.Cfg()
        _bypass.value = emptySet()
        Engine.setBypass("")
        _warpIdentity.value = null
        NetworkMemory.clear(ctx)
        _memoryProfiles.value = emptyList()
        _doctor.value = DoctorState()
        _trust.value = TrustState()
    }
}
// rebuild 20261215143433










