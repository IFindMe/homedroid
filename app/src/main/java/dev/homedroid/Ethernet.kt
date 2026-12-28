package dev.homedroid

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * The Ethernet page's backend: the status of wired interfaces plus an optional PPPoE login for a
 * USB Ethernet adapter (see [EthernetCore] for the parsing and the root scripts).
 *
 * The plain status probe (`ip`) needs no root and runs in the background; [json] always answers
 * with the cached result so GET /api/ethernet never blocks. The PPPoE part needs root: it is only
 * probed and only acts through the shared root shell when [Root.ready], and connect/disconnect run
 * on this class's own worker so the dashboard gets one answer per request.
 */
class Ethernet private constructor(context: Context) {
    private val ctx: Context = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ethernet").apply { isDaemon = true } }

    @Volatile private var cached: JSONObject = EthernetCore.statusJson(emptyList(), emptyList(), null, null)
    @Volatile private var cachedAt = 0L
    @Volatile private var refreshing = false
    /** The prereq probe changes only when packages or rootfs change; 60 s is plenty. */
    @Volatile private var prereq: EthernetCore.Prereq? = null
    @Volatile private var prereqAt = 0L
    @Volatile private var lastError: String? = null

    private val rootfs: String get() = File(ctx.filesDir, "alpine").path

    // ---- status ---------------------------------------------------------------------------------

    /** The last probe result, with the latest action error attached. */
    fun json(): JSONObject {
        val out = JSONObject(cached.toString())
        lastError?.let { out.put("error", it) }
        return out
    }

    /** Re-probes in the background when the cache is older than [minAgeMs]; never blocks the caller. */
    fun refresh(minAgeMs: Long = 4000) {
        if (System.currentTimeMillis() - cachedAt < minAgeMs) return
        if (!refreshing) {
            refreshing = true
            try { worker.execute { try { cached = probe(); cachedAt = System.currentTimeMillis() } catch (_: Exception) {} finally { refreshing = false } } } catch (_: Exception) { refreshing = false }
        }
    }

    private fun exec(vararg argv: String): String = try {
        val p = ProcessBuilder(*argv).redirectErrorStream(true).start()
        val out = StringBuilder()
        p.inputStream.bufferedReader().use { r -> while (out.length < 64 * 1024) { val line = r.readLine() ?: break; out.append(line).append('\n') } }
        p.waitFor()
        out.toString()
    } catch (_: Exception) { "" }

    private fun probe(): JSONObject {
        val links = EthernetCore.parseLinks(exec("/system/bin/ip", "-o", "link", "show"))
        val addrs = exec("/system/bin/ip", "-o", "-4", "addr", "show").lines().mapNotNull(EthernetCore::parseAddr)
        val default = RootHotspotRoutingCore.defaultRoutes(exec("/system/bin/ip", "-4", "route", "show"))
            .firstOrNull { EthernetCore.validIface(it.iface) && it.iface != "lo" }
        val cfg = Config(ctx)
        var pppoe: JSONObject? = null
        if (Root.get(ctx).ready) {
            val now = System.currentTimeMillis()
            val p = prereq?.takeIf { now - prereqAt < 60_000 } ?: run {
                val r = Root.get(ctx).run(EthernetCore.prereqScript(rootfs))
                if (!r.ok) null else EthernetCore.parsePrereq(r.output).also { prereq = it; prereqAt = now }
            }
            val session = EthernetCore.parseSession(Root.get(ctx).run(EthernetCore.sessionScript()).output)
            pppoe = JSONObject()
                .put("rootReady", true)
                .put("configured", cfg.pppoeUser.isNotEmpty())
                .put("user", cfg.pppoeUser)
                .put("autoReconnect", cfg.pppoeAuto)
                .put("pppd", p?.pppd ?: false)
                .put("plugin", p?.plugin ?: "")
                .put("devPpp", p?.devPpp ?: false)
                .put("session", JSONObject()
                    .put("up", session.up)
                    .put("address", session.address ?: JSONObject.NULL)
                    .put("defaultIface", session.defaultIface ?: JSONObject.NULL)
                    .put("running", session.running))
        }
        return EthernetCore.statusJson(links, addrs, default, pppoe)
    }

    // ---- actions (POST /api/ethernet) --------------------------------------------------------------

    /** Runs [task] on the worker and waits; the dashboard's explicit Connect/Disconnect only. */
    private fun act(task: () -> JSONObject): JSONObject? = try {
        worker.submit<JSONObject>(task).get(RootCore.COMMAND_TIMEOUT_MS * 4, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: Exception) { null }

    private fun error(message: String, status: Int = 400): Response =
        Response.json(JSONObject().put("error", message), status)

    fun handle(r: Request, seg: List<String>): Response {
        if (seg.isNotEmpty()) return Response.error(404, "No such ethernet endpoint")
        val cfg = Config(ctx)
        return when (r.method) {
            "GET" -> { refresh(); Response.json(json()) }
            "POST" -> {
                val b = r.json()
                var changed = false
                if (b.has("user")) {
                    val user = b.optString("user")
                    if (user.isNotEmpty() && !EthernetCore.validUser(user)) return error("The PPPoE username holds a character this phone cannot use (letters, digits and symbols, no spaces or quotes)")
                    cfg.pppoeUser = user; changed = true
                }
                if (b.has("pass")) {
                    val pass = b.optString("pass")
                    if (!EthernetCore.validPass(pass)) return error("The PPPoE password holds a character this phone cannot use (printable symbols, no spaces or quotes)")
                    cfg.pppoePass = pass; changed = true
                }
                if (b.has("autoReconnect")) { cfg.pppoeAuto = b.optBoolean("autoReconnect"); changed = true }
                when {
                    b.optBoolean("connect") -> {
                        if (!Root.get(ctx).ready) return error("Turn on root features and grant root access first", 409)
                        val out = act { connect(cfg) } ?: return error("The command did not finish in time", 502)
                        lastError = out.optString("error").takeIf { it.isNotEmpty() }
                        prereq = null // the connect may have changed /dev/ppp
                        return Response.json(out, if (out.has("error")) 502 else 200)
                    }
                    b.optBoolean("disconnect") -> {
                        if (!Root.get(ctx).ready) return error("Turn on root features and grant root access first", 409)
                        val out = act { disconnect(cfg) } ?: return error("The command did not finish in time", 502)
                        lastError = out.optString("error").takeIf { it.isNotEmpty() }
                        return Response.json(out, if (out.has("error")) 502 else 200)
                    }
                    changed -> { refresh(0); Response.json(json()) }
                    else -> Response.json(json())
                }
            }
            else -> Response.error(405, "GET or POST only")
        }
    }

    /** Connects the first wired adapter with carrier. Runs on the worker with root granted. */
    private fun connect(cfg: Config): JSONObject {
        val user = cfg.pppoeUser
        if (user.isEmpty()) return JSONObject().put("error", "Set the PPPoE username first")
        val links = EthernetCore.parseLinks(exec("/system/bin/ip", "-o", "link", "show"))
        val iface = EthernetCore.wiredIfaces(links).firstOrNull()
            ?: return JSONObject().put("error", "No Ethernet adapter with a cable is up")
        val root = Root.get(ctx)
        val pre = root.run(EthernetCore.prereqScript(rootfs))
        if (!pre.ok) return JSONObject().put("error", pre.outcome.detail.ifEmpty { "The root command failed" })
        val p = EthernetCore.parsePrereq(pre.output)
        if (!p.pppd || p.plugin == null) return JSONObject().put("error", "The PPPoE engine (pppd with the rp-pppoe plugin) was not found in the Alpine rootfs")
        if (!p.devPpp) root.run("mknod /dev/ppp c 108 0 2>/dev/null || true")
        val out = root.run(EthernetCore.connectScript(iface, user, cfg.pppoePass, rootfs, p.plugin.removePrefix(rootfs)))
        val session = EthernetCore.parseSession(out.output)
        return if (session.up) JSONObject().put("ok", true)
        else JSONObject().put("error", out.outcome.detail.ifEmpty { "pppd did not bring ppp0 up — check the PPPoE account and the cable" })
    }

    private fun disconnect(cfg: Config): JSONObject {
        val out = Root.get(ctx).run(EthernetCore.disconnectScript(rootfs))
        return if (out.ok) JSONObject().put("ok", true) else JSONObject().put("error", out.outcome.detail.ifEmpty { "The disconnect command failed" })
    }

    /**
     * Re-establishes a saved session when auto-reconnect is on: server start and every reconcile
     * call this (like [Root.refresh]); it does nothing without root, credentials or a cable.
     */
    fun startAuto() {
        val cfg = Config(ctx)
        if (!cfg.pppoeAuto || cfg.pppoeUser.isEmpty() || !Root.get(ctx).ready) return
        try {
            worker.execute {
                val session = EthernetCore.parseSession(Root.get(ctx).run(EthernetCore.sessionScript()).output)
                if (!session.up) runCatching { connect(cfg) }
            }
        } catch (_: Exception) {}
    }

    companion object {
        @Volatile private var instance: Ethernet? = null
        fun get(ctx: Context): Ethernet = instance ?: synchronized(this) {
            instance ?: Ethernet(ctx.applicationContext).also { instance = it }
        }
    }
}