package dev.homedroid

import android.content.Context

/** User settings, persisted in private SharedPreferences. */
class Config(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)
    /** Tokens and passwords, encrypted with a keystore key (older plaintext values move over on read). */
    private val secrets = SecretStore(prefs)

    /**
     * App language: [LocaleCore.SYSTEM] follows the phone, [LocaleCore.ENGLISH] and
     * [LocaleCore.PORTUGUESE_BRAZIL] and [LocaleCore.ARABIC] pin it. Read by [MobileActivity] before the screen is built.
     */
    var language: String
        get() = LocaleCore.normalize(prefs.getString("language", LocaleCore.DEFAULT))
        set(v) = prefs.edit().putString("language", LocaleCore.normalize(v)).apply()

    /** Native phone interface only: system, light, dark or oled (true black for OLED screens). */
    var appearance: String
        get() = prefs.getString("appearance", "system")!!
        set(v) = prefs.edit().putString("appearance", v).apply()

    /** Native phone interface only: colours from the wallpaper on Android 12+. */
    var dynamicColor: Boolean
        get() = prefs.getBoolean("dynamic_color", true)
        set(v) = prefs.edit().putBoolean("dynamic_color", v).apply()

    /** Overview only: hold the screen on, for a phone used as a status display. Off lets it time out. */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", false)
        set(v) = prefs.edit().putBoolean("keep_screen_on", v).apply()

    /** Switch an untouched Overview to a dim, drifting standby view (see [BurnIn]). */
    var burnInProtection: Boolean
        get() = prefs.getBoolean("burn_in", true)
        set(v) = prefs.edit().putBoolean("burn_in", v).apply()

    /** Minutes without a touch before the standby view. */
    var standbyMinutes: Int
        get() = prefs.getInt("standby_minutes", BurnIn.DEFAULT_MINUTES).coerceIn(1, 60)
        set(v) = prefs.edit().putInt("standby_minutes", v.coerceIn(1, 60)).apply()

    /** The master switch for root features ([Root]). Off by default: `su` is never called until it's on. */
    var rootEnabled: Boolean
        get() = prefs.getBoolean("root_enabled", false)
        set(v) = prefs.edit().putBoolean("root_enabled", v).apply()

    /** Whether the root feature [id] is switched on. */
    fun rootFeatureEnabled(id: String) = prefs.getBoolean("root_feature_$id", false)
    fun setRootFeatureEnabled(id: String, on: Boolean) = prefs.edit().putBoolean("root_feature_$id", on).apply()

    /** The saved settings of root feature [id] as JSON text; "{}" when none were saved. Never holds secrets. */
    fun rootFeatureSettings(id: String): String = prefs.getString("root_settings_$id", null) ?: "{}"
    fun setRootFeatureSettings(id: String, json: String) = prefs.edit().putString("root_settings_$id", json).apply()

    /** The Hotspot (see [Hotspot]); it starts and stops with the server while this is on. */
    var hotspotEnabled: Boolean
        get() = prefs.getBoolean("hotspot", false)
        set(v) = prefs.edit().putBoolean("hotspot", v).apply()

    var hotspotName: String
        get() = HotspotCore.networkName(prefs.getString("hotspot_name", "").orEmpty())
        set(v) = prefs.edit().putString("hotspot_name", HotspotCore.networkName(v)).apply()

    /** The group's WPA2 passphrase, made on first use. */
    var hotspotPassphrase: String
        get() = secrets.get("hotspot_passphrase")?.takeIf(HotspotCore::validPassphrase)
            ?: HotspotCore.newPassphrase().also { secrets.put("hotspot_passphrase", it) }
        set(v) = secrets.put("hotspot_passphrase", v)

    /** "auto", "2.4" or "5". */
    var hotspotBand: String
        get() = prefs.getString("hotspot_band", "auto")!!.let { HotspotCore.bandName(HotspotCore.bandCode(it) ?: 0) }
        set(v) = prefs.edit().putString("hotspot_band", HotspotCore.bandName(HotspotCore.bandCode(v) ?: 0)).apply()

    /**
     * Whether hotspot clients' internet goes through the phone's VPN instead of its normal connection
     * (like hotspot tethering, which bypasses a VPN). Falls back to the normal connection while no VPN is active.
     */
    var hotspotShareVpn: Boolean
        get() = prefs.getBoolean("hotspot_share_vpn", false)
        set(v) = prefs.edit().putBoolean("hotspot_share_vpn", v).apply()

    /** The PPPoE login for the USB Ethernet adapter (see [Ethernet]); encrypted like the hotspot passphrase. */
    var pppoeUser: String
        get() = secrets.get("pppoe_user") ?: ""
        set(v) = run { if (v.isEmpty()) secrets.remove("pppoe_user") else secrets.put("pppoe_user", v) }

    var pppoePass: String
        get() = secrets.get("pppoe_pass") ?: ""
        set(v) = run { if (v.isEmpty()) secrets.remove("pppoe_pass") else secrets.put("pppoe_pass", v) }

    /** Re-establish the PPPoE session automatically: on server start and whenever root features re-apply. */
    var pppoeAuto: Boolean
        get() = prefs.getBoolean("pppoe_auto", false)
        set(v) = prefs.edit().putBoolean("pppoe_auto", v).apply()
    /** Set while an update from the dashboard installs, so the server comes back afterwards. */
    var resumeAfterUpdate: Boolean
        get() = prefs.getBoolean("resume_after_update", false)
        // commit(), not apply(): the process is killed as soon as the update installs.
        set(v) { prefs.edit().putBoolean("resume_after_update", v).commit() }

    /** "Update modules automatically" (off by default), its daily window and the date its window last ran (see [AutoUpdateCore]). */
    var modulesAutoUpdate: AutoUpdateCore.Schedule
        get() = AutoUpdateCore.Schedule(
            prefs.getBoolean("modules_auto", false),
            AutoUpdateCore.parseTime(prefs.getString("modules_auto_start", AutoUpdateCore.DEFAULT_START)) ?: AutoUpdateCore.parseTime(AutoUpdateCore.DEFAULT_START)!!,
            prefs.getInt("modules_auto_hours", AutoUpdateCore.DEFAULT_HOURS).takeIf(AutoUpdateCore::validHours) ?: AutoUpdateCore.DEFAULT_HOURS,
            AutoUpdateCore.parseDays(prefs.getString("modules_auto_days", "")),
        )
        set(v) = prefs.edit().putBoolean("modules_auto", v.enabled).putString("modules_auto_start", AutoUpdateCore.formatTime(v.startMinute))
            .putInt("modules_auto_hours", v.hours).putString("modules_auto_days", AutoUpdateCore.formatDays(v.days)).apply()

    var modulesAutoLastDay: String
        get() = prefs.getString("modules_auto_last_day", "").orEmpty()
        set(v) = prefs.edit().putString("modules_auto_last_day", v).apply()

    /** The module ids selected for cluster sync, as a JSON array (the Sync page's selection). */
    var syncModules: String
        get() = prefs.getString("sync_modules", "[]").orEmpty()
        set(v) = prefs.edit().putString("sync_modules", v).apply()

    /**
     * Keep Homedroid's own logs (service output, install jobs, the web access log, SSH session
     * and shell history, the MCP audit log) in memory only, to spare the phone's flash storage.
     * Off by default. Change it through [ServerService.applyLogStorage], which also updates [LogStore].
     */
    var memoryOnlyLogs: Boolean
        get() = prefs.getBoolean("memory_only_logs", false)
        set(v) = prefs.edit().putBoolean("memory_only_logs", v).apply()

    var autostart: Boolean
        get() = prefs.getBoolean("autostart", true)
        set(v) = prefs.edit().putBoolean("autostart", v).apply()

    var tailscaleEnabled: Boolean
        get() = prefs.getBoolean("tailscale", false)
        set(v) = prefs.edit().putBoolean("tailscale", v).apply()

    /** Optional; without one, the dashboard shows a login link instead. */
    var tailscaleAuthKey: String
        get() = secrets.get("tailscale_authkey").orEmpty()
        set(v) = secrets.put("tailscale_authkey", v)

    /** Tailscale API access token used to define and approve Tailscale Services (encrypted). */
    var tailscaleApiToken: String
        get() = secrets.get("tailscale_api_token").orEmpty()
        set(v) = secrets.put("tailscale_api_token", v)

    /** Approval state of Service hosts by service name, as JSON; updated after applying settings. */
    var tailscaleServiceApprovals: String
        get() = prefs.getString("tailscale_service_approvals", "{}")!!
        set(v) = prefs.edit().putString("tailscale_service_approvals", v).apply()

    /** Optional Headscale-style login server (https URL); empty is Tailscale's own. See TailscaleLoginCore. */
    var tailscaleLoginServer: String
        get() = prefs.getString("tailscale_login_server", "")!!
        set(v) = prefs.edit().putString("tailscale_login_server", v).apply()

    /** The login server the node was last brought up with, to know when a change needs a fresh login. */
    var tailscaleLoginServerApplied: String
        get() = prefs.getString("tailscale_login_server_applied", "")!!
        set(v) = prefs.edit().putString("tailscale_login_server_applied", v).apply()

    var tailscaleHostname: String
        get() = prefs.getString("tailscale_hostname", null) ?: "homedroid"
        set(v) = prefs.edit().putString("tailscale_hostname", v).apply()

    var tailscaleExitNode: Boolean
        get() = prefs.getBoolean("tailscale_exit_node", false)
        set(v) = prefs.edit().putBoolean("tailscale_exit_node", v).apply()

    /** Subnets to advertise, comma-separated CIDRs, e.g. the home LAN. */
    var tailscaleRoutes: String
        get() = prefs.getString("tailscale_routes", "")!!
        set(v) = prefs.edit().putString("tailscale_routes", v).apply()

    var tailscaleTags: String
        get() = prefs.getString("tailscale_tags", "")!!
        set(v) = prefs.edit().putString("tailscale_tags", v).apply()

    /** How the dashboard is published over HTTPS: "off", "tailnet" (Serve) or "funnel". */
    var tailscaleServe: String
        get() = prefs.getString("tailscale_serve", "off")!!
        set(v) = prefs.edit().putString("tailscale_serve", v).apply()

    /** A SOCKS5 and HTTP proxy on localhost so programs on the phone can reach the tailnet. */
    var tailscaleProxy: Boolean
        get() = prefs.getBoolean("tailscale_proxy", false)
        set(v) = prefs.edit().putBoolean("tailscale_proxy", v).apply()

    /** Per-app Serve/Funnel routes as JSON ({appId: {mode, port, listen}}); see TailscaleServeCore. */
    var tailscaleAppRoutes: String
        get() = prefs.getString("tailscale_app_routes", "{}")!!
        set(v) = prefs.edit().putString("tailscale_app_routes", v).apply()

    /** Host folder for an app's bulk data, or null to keep it inside Alpine. */
    fun storageDir(app: AppDef): String? = prefs.getString("storage.${app.storageKey}", null)

    fun setStorageDir(app: AppDef, dir: String?) =
        prefs.edit().apply {
            if (dir == null) remove("storage.${app.storageKey}") else putString("storage.${app.storageKey}", dir)
        }.apply()

    /** Installed apps the user switched off; they stay installed but don't run. */
    fun isDisabled(id: String) = prefs.getBoolean("disabled.$id", false)

    /**
     * Hook fired whenever a module is enabled (every path goes through [setDisabled]): the cluster
     * auto-claims unclaimed modules for this phone there ([Sync.autoClaim]). Set by ServerService;
     * never steals from another phone, so enabling is always safe.
     */
    @Volatile var onModuleEnabled: ((String) -> Unit)? = null

    fun setDisabled(id: String, off: Boolean) = prefs.edit().putBoolean("disabled.$id", off).apply().also {
        if (!off) onModuleEnabled?.invoke(id)
    }

    /**
     * The cluster dataset the user picked for [id] on the Shared data page: the id of the phone
     * whose read-only copy this phone holds ("Available offline"), or "" for this phone's own
     * local data. Null when the user never picked; [Sync.sourceOf] then means local data —
     * holding a copy is opt-in.
     */
    fun syncSourceStored(id: String): String? = prefs.getString("syncsource.$id", null)

    fun setSyncSource(id: String, ownerId: String) = prefs.edit().putString("syncsource.$id", ownerId).apply()

    /**
     * The owner phone id a foreign-owned module fails over to when the owner is gone (the storage
     * dialog's "Shared data from <phone>" option), or null when the option is off. The module then
     * runs here on its synced copy while the owner is gone or not running it, and stops again when
     * the owner runs it — see [SyncCore.failoverRun].
     */
    fun sharedRunStored(id: String): String? = prefs.getString("sharedrun.$id", null)

    fun setSharedRun(id: String, ownerId: String) = prefs.edit().apply {
        if (ownerId.isEmpty()) remove("sharedrun.$id") else putString("sharedrun.$id", ownerId)
    }.apply()

    /** Modules [id] waits for before it starts (the user's choice, on top of the catalog's); see [StartOrderCore]. */
    fun startAfter(id: String): List<String> = StartOrderCore.parse(prefs.getString("startafter.$id", null))

    fun setStartAfter(id: String, ids: List<String>) =
        prefs.edit().apply {
            if (ids.isEmpty()) remove("startafter.$id") else putString("startafter.$id", StartOrderCore.encode(ids))
        }.apply()

    /** Password for the web dashboard, generated on first use. */
    var dashboardPassword: String
        // An unreadable one is not replaced: no password matches "" until the keystore recovers
        // or the user sets a new password on the phone.
        get() = secrets.get("dashboard_password")
            ?: if (secrets.unreadable("dashboard_password")) "" else randomPassword().also { secrets.put("dashboard_password", it) }
        set(value) = secrets.put("dashboard_password", value)

    private fun randomPassword(): String {
        val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"
        val rnd = java.security.SecureRandom()
        return (1..12).map { alphabet[rnd.nextInt(alphabet.length)] }.chunked(4)
            .joinToString("-") { it.joinToString("") }
    }

    /** Expiring hashed sessions and failed-password counters. Legacy sessions require a new login. */
    var dashboardAuth: String
        get() = prefs.getString("dashboard_auth_v2", "{}")!!
        set(v) {
            // Persist before accepting a new session or another attempt, including across process death.
            check(prefs.edit().remove("dashboard_sessions").putString("dashboard_auth_v2", v).commit()) {
                "Could not persist authentication state"
            }
        }

    val dashboardPort: Int get() = 8800



    companion object {

        /** Ports an app may listen on, minus the ones Homedroid itself uses. */
        fun validPort(port: Int) = port in 1024..65535 && port != 8800 && port != 8801 && port != 8080
    }
}
