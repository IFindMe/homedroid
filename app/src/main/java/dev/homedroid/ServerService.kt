package dev.homedroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service that owns the [Supervisor]. It holds a partial wakelock and a Wi-Fi lock
 * so the CPU and radio stay up with the screen off, and a multicast lock so SSDP and mDNS
 * discovery (Jellyfin, DLNA, cluster pairing) keeps working while the server runs.
 */
class ServerService : Service() {
    companion object {
        private const val ACTION_RESTART = "dev.homedroid.RESTART"
        private const val ACTION_RECONCILE = "dev.homedroid.RECONCILE"
        private const val ACTION_INSTALL = "dev.homedroid.INSTALL"
        private const val ACTION_UNINSTALL = "dev.homedroid.UNINSTALL"
        private const val ACTION_CLEAR = "dev.homedroid.CLEAR"
        private const val ACTION_UPDATE = "dev.homedroid.UPDATE"
        private const val ACTION_UPDATE_ALL = "dev.homedroid.UPDATE_ALL"
        private const val ACTION_MINECRAFT_VERSION = "dev.homedroid.MINECRAFT_VERSION"
        private const val ACTION_EXPORT = "dev.homedroid.EXPORT"
        private const val ACTION_IMPORT = "dev.homedroid.IMPORT"
        private const val EXTRA_FILE = "file"
        private const val EXTRA_LIBRARY = "library"
        private const val EXTRA_PROGRAMS = "programs"
        private const val EXTRA_DESTINATION = "destination"
        private const val EXTRA_STAGED = "staged"
        private const val EXTRA_APP = "app"
        private const val EXTRA_APPS = "apps"
        private const val EXTRA_SERVICES = "services"
        private const val EXTRA_VERSION = "version"
        private const val EXTRA_DELETE_DATA = "deleteData"
        private const val EXTRA_DELETE_LIBRARY = "deleteLibrary"
        private const val EXTRA_DELETE_CLUSTER = "deleteCluster"
        private const val ACTION_COPY = "dev.homedroid.COPY"
        private const val EXTRA_FROM = "from"
        // The Cluster page's copy dialog: what travels to the other phone. The source phone is
        // never stopped or removed by a copy — that stays the user's own manual step.
        private const val EXTRA_COPY_LIBRARY = "copyLibrary"
        private const val EXTRA_COPY_DATA = "copyData"
        private const val EXTRA_COPY_IMAGE = "copyImage"
        private const val CHANNEL = "server"
        private const val NOTIFICATION_ID = 1
        // Keep stop/start ordered even if Android creates a new service while the old one stops.
        @Volatile private var workerThread: Thread? = null
        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "homedroid-server").also { workerThread = it }
        }

        @Volatile
        var supervisor: Supervisor? = null
            private set

        val running get() = supervisor != null

        /** Includes startup/restarts, while the supervisor may be temporarily absent. */
        @Volatile var active = false
            private set

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ServerService::class.java))
        }

        fun restart(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ServerService::class.java).setAction(ACTION_RESTART))
        }

        /** Reconciles running daemons with current config; only added, removed, changed, or [forceRestart] daemons cycle. */
        fun reconcile(ctx: Context, forceRestart: Collection<String> = emptyList()) {
            val intent = Intent(ctx, ServerService::class.java).setAction(ACTION_RECONCILE)
            if (forceRestart.isNotEmpty()) intent.putStringArrayListExtra(EXTRA_SERVICES, ArrayList(forceRestart))
            ctx.startForegroundService(intent)
        }

        /**
         * Runs [block] with only [app]'s services stopped and starts them again afterwards, from a
         * dashboard thread (an export download writes its temp file this way). Does nothing extra
         * when the server is not running or the module is off.
         */
        fun withModuleStopped(app: AppDef, block: () -> Unit) {
            val svc = current ?: return block()
            svc.pauseOnly()(app, block)
        }

        /**
         * Saves the "keep logs in memory only" setting and applies it without a full restart:
         * service and job logs follow [LogStore] at once, the shell startup file is rewritten
         * (new shells only), and a reconcile restarts just the terminal daemon (its session-log argument changes).
         */
        fun applyLogStorage(ctx: Context, memoryOnly: Boolean) {
            val cfg = Config(ctx)
            LogStore.setMemoryOnly(memoryOnly)
            if (cfg.memoryOnlyLogs == memoryOnly) return
            cfg.memoryOnlyLogs = memoryOnly
            val app = ctx.applicationContext
            Thread({
                runCatching { Alpine(app, Paths(app)).refreshShellRc() }
                if (active) reconcile(app)
            }, "log-storage").apply { isDaemon = true; start() }
        }

        fun install(ctx: Context, app: AppDef) = startJob(ctx, ACTION_INSTALL, app)

        /** Brings [app] to the newest version: its Alpine packages, images and install script. Data is kept. */
        fun update(ctx: Context, app: AppDef) = startJob(ctx, ACTION_UPDATE, app)

        /** Updates each app in [ids] sequentially, pausing and restarting only the affected apps. */
        fun updateAll(ctx: Context, ids: List<String>) {
            if (ids.isEmpty()) return
            ctx.startForegroundService(
                Intent(ctx, ServerService::class.java).setAction(ACTION_UPDATE_ALL)
                    .putStringArrayListExtra(EXTRA_APPS, ArrayList(ids))
            )
        }

        /** Exports [module] as a `.tar.gz` to a folder on a drive, as one job queued behind any install or update. */
        fun exportModule(ctx: Context, module: String, library: Boolean, programs: Boolean, destination: String) {
            ctx.startForegroundService(
                Intent(ctx, ServerService::class.java).setAction(ACTION_EXPORT)
                    .putExtra(EXTRA_APP, module).putExtra(EXTRA_LIBRARY, library).putExtra(EXTRA_PROGRAMS, programs).putExtra(EXTRA_DESTINATION, destination)
            )
        }

        /** Imports the `.tar.gz` at [file] into [module]; a staged upload ([staged]) is deleted after the job. */
        fun importModule(ctx: Context, module: String, file: String, staged: Boolean) {
            ctx.startForegroundService(
                Intent(ctx, ServerService::class.java).setAction(ACTION_IMPORT)
                    .putExtra(EXTRA_APP, module).putExtra(EXTRA_FILE, file).putExtra(EXTRA_STAGED, staged)
            )
        }

        /** Removes [app]; with [deleteData] also its settings and database, with [deleteLibrary] its library. */
        fun uninstall(ctx: Context, app: AppDef, deleteData: Boolean = false, deleteLibrary: Boolean = false) =
            startJob(ctx, ACTION_UNINSTALL, app, deleteData, deleteLibrary)

        /** Resets [app] to a fresh install: settings and database go; the library only with [deleteLibrary]. */
        fun clearData(ctx: Context, app: AppDef, deleteLibrary: Boolean, deleteCluster: Boolean) =
            startJob(ctx, ACTION_CLEAR, app, true, deleteLibrary, deleteCluster)

        private fun startJob(
            ctx: Context, action: String, app: AppDef, deleteData: Boolean = false, deleteLibrary: Boolean = false,
            deleteCluster: Boolean = false,
        ) {
            ctx.startForegroundService(
                Intent(ctx, ServerService::class.java).setAction(action).putExtra(EXTRA_APP, app.id)
                    .putExtra(EXTRA_DELETE_DATA, deleteData).putExtra(EXTRA_DELETE_LIBRARY, deleteLibrary)
                    .putExtra(EXTRA_DELETE_CLUSTER, deleteCluster)
            )
        }

        /** Copies app [id] from cluster member [from]: installs it here with the picked parts. */
        fun copy(ctx: Context, id: String, from: String, library: Boolean, data: Boolean, image: Boolean) {
            ctx.startForegroundService(
                Intent(ctx, ServerService::class.java).setAction(ACTION_COPY)
                    .putExtra(EXTRA_APP, id).putExtra(EXTRA_FROM, from)
                    .putExtra(EXTRA_COPY_LIBRARY, library).putExtra(EXTRA_COPY_DATA, data)
                    .putExtra(EXTRA_COPY_IMAGE, image)
            )
        }

        @Volatile private var current: ServerService? = null

        /** Runs [block] on the job queue, after any install already queued; null if the service is off. */
        fun submitJob(block: () -> Unit): java.util.concurrent.Future<*>? =
            current?.installer?.let { try { it.submit(block) } catch (_: java.util.concurrent.RejectedExecutionException) { null } }

        /** Installs Paper [version] with its required Java runtime and restarts Minecraft if enabled. */
        fun switchMinecraftVersion(ctx: Context, version: String) {
            ctx.startForegroundService(
                Intent(ctx, ServerService::class.java).setAction(ACTION_MINECRAFT_VERSION).putExtra(EXTRA_VERSION, version)
            )
        }

        fun syncAuthGates() {
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ServerService::class.java))
        }
    }

    @Volatile private var stopping = false
    private var ownedSupervisor: Supervisor? = null

    // App installs can take many minutes; they run beside the supervisor, one at a time.
    private val installer = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var dashboard: Dashboard? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = true
        // Install and update output survives the app being killed or updated, unless the user
        // keeps logs in memory only; set that before anything logs.
        LogStore.setMemoryOnly(Config(this).memoryOnlyLogs)
        Jobs.log.persistTo(java.io.File(Paths(this).logs, "jobs.log"))
        startInForeground()
        // Dock mode's "open when charging" listens for the charger while the server runs.
        DockLauncher.register(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homedroid:server")
            .apply { setReferenceCounted(false); acquire() }
        @Suppress("DEPRECATION")
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "homedroid:server")
            .apply { setReferenceCounted(false); acquire() }
        // Without this, Wi-Fi drivers drop multicast and broadcast frames, so SSDP and mDNS
        // clients only find Jellyfin and other services intermittently.
        multicastLock = getSystemService(WifiManager::class.java)
            .createMulticastLock("homedroid:discovery")
            .apply { setReferenceCounted(false); acquire() }
        dashboard = Dashboard(this).also {
            try {
                it.start()
            } catch (e: java.io.IOException) {
                Jobs.line("dashboard could not start: ${e.message}")
            }
        }
        current = this
        worker.execute(::launch)
        // Home-screen widgets, if any are placed. A failure must not cancel the schedule.
        scheduler.scheduleWithFixedDelay({ runCatching { StatusWidget.refresh(this) } }, 5, 60, TimeUnit.SECONDS)
        // Opt-in automatic updates (both off by default); stops with the service like the other schedules.
        scheduler.scheduleWithFixedDelay(::autoUpdateTick, 90, 60, TimeUnit.SECONDS)
        // The cluster failover heartbeat (docs/design/sync.md): tell members which owned modules
        // this phone runs, and re-evaluate local failover — a beat that stopped arriving means the
        // owner is gone (modules run here on their shared copies at once), a beat arriving means
        // the owner is back (those modules stop here at once).
        scheduler.scheduleWithFixedDelay(
            { runCatching { heartbeatTick() } },
            SyncCore.BEAT_INTERVAL_MS, SyncCore.BEAT_INTERVAL_MS, TimeUnit.MILLISECONDS,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RESTART -> worker.execute { shutdown(); launch() }
            ACTION_RECONCILE -> {
                val forced = intent.getStringArrayListExtra(EXTRA_SERVICES).orEmpty().toSet()
                worker.execute { reconcileNow(forced) }
            }
            ACTION_INSTALL, ACTION_UNINSTALL, ACTION_CLEAR, ACTION_UPDATE -> {
                val id = intent.getStringExtra(EXTRA_APP)
                val action = intent.action!!
                val deleteData = intent.getBooleanExtra(EXTRA_DELETE_DATA, false)
                val deleteLibrary = intent.getBooleanExtra(EXTRA_DELETE_LIBRARY, false)
                val deleteCluster = intent.getBooleanExtra(EXTRA_DELETE_CLUSTER, false)
                installer.execute { runJob(id, action, deleteData, deleteLibrary, deleteCluster) }
            }
            ACTION_UPDATE_ALL -> {
                val ids = intent.getStringArrayListExtra(EXTRA_APPS).orEmpty()
                installer.execute { runUpdateAllJob(ids) }
            }
            ACTION_COPY -> {
                val id = intent.getStringExtra(EXTRA_APP) ?: return START_STICKY
                val from = intent.getStringExtra(EXTRA_FROM) ?: return START_STICKY
                val library = intent.getBooleanExtra(EXTRA_COPY_LIBRARY, false)
                val data = intent.getBooleanExtra(EXTRA_COPY_DATA, true)
                val image = intent.getBooleanExtra(EXTRA_COPY_IMAGE, true)
                installer.execute { runCopyApp(id, from, library, data, image) }
            }
            ACTION_EXPORT -> {
                val module = intent.getStringExtra(EXTRA_APP) ?: return START_STICKY
                val destination = intent.getStringExtra(EXTRA_DESTINATION) ?: return START_STICKY
                val library = intent.getBooleanExtra(EXTRA_LIBRARY, false)
                val programs = intent.getBooleanExtra(EXTRA_PROGRAMS, false)
                installer.execute { runExportJob(module, library, programs, destination) }
            }
            ACTION_IMPORT -> {
                val module = intent.getStringExtra(EXTRA_APP) ?: return START_STICKY
                val file = intent.getStringExtra(EXTRA_FILE) ?: return START_STICKY
                val staged = intent.getBooleanExtra(EXTRA_STAGED, false)
                installer.execute { runImportJob(module, file, staged) }
            }
            ACTION_MINECRAFT_VERSION -> {
                val version = intent.getStringExtra(EXTRA_VERSION) ?: return START_STICKY
                installer.execute { runMinecraftVersionJob(version) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        DockLauncher.unregister(this)
        stopping = true
        active = false
        if (current === this) current = null
        installer.shutdownNow()
        scheduler.shutdownNow()
        worker.execute(::shutdown)
        dashboard?.stop()
        val app = applicationContext
        Thread({ runCatching { StatusWidget.refresh(app) } }, "widget").start()
        multicastLock?.release()
        wifiLock?.release()
        wakeLock?.release()
        super.onDestroy()
    }

    private fun launch() {
        if (stopping) return
        try {
            startSupervisor()
        } catch (e: Exception) {
            Jobs.line("Server startup failed: ${e.message ?: e.javaClass.simpleName}")
            stopSelf()
        }
    }

    private fun startSupervisor() {
        val paths = Paths(this).also { it.ensure() }
        val alpine = Alpine(this, paths)
        refreshAlpine(paths, alpine)
        alpine.refreshShellRc()
        val cfg = Config(this)
        // Cluster sync (docs/design/sync.md): enabling a module auto-claims it for this phone
        // (never steals from another phone), and a registry change from a peer reconciles so the
        // one-instance rule takes effect without waiting for the next action.
        cfg.onModuleEnabled = { id -> Sync.autoClaim(this, id) }
        // A registry change from a peer (claim, conflict resolution, member departure) reconciles
        // so the one-instance rule takes effect, and re-applies the engine's folders so their
        // roles follow the new ownership.
        Sync.onRegistryChanged = {
            ServerService.reconcile(it)
            Sync.applyFolders(it)
        }
        val next = Supervisor(
            paths, Services.enabled(this, paths, cfg, skipAppIds = PausedApps.snapshot()),
            rootSignal = RootChroot.stopHook(this), onExit = RootChroot.exitHook(this),
            startWaits = Services.startWaits(this, paths, cfg, skipAppIds = PausedApps.snapshot()),
        )
        if (stopping) return
        ownedSupervisor = next
        supervisor = next
        next.start()
        // Root features (opt-in) re-apply themselves in the background; nothing runs su while they're off.
        Root.get(this).refresh()
        Ethernet.get(this).startAuto()
        // tailscaled keeps its own state, but settings changed while it was off still need applying.
        if (cfg.tailscaleEnabled) Thread({ runCatching { Tailscale(paths, cfg).apply() } }, "tailscale-up").apply { isDaemon = true; start() }
        // Tell the cluster right away which owned modules this phone runs: a replica whose owner
        // just came back stops its failover copies on this first beat instead of waiting a tick.
        Cluster.instance?.sendHeartbeat(ownedRunningIds())
    }

    /**
     * The cluster heartbeat, both directions ([SyncCore.BEAT_INTERVAL_MS]): send the modules this
     * phone owns and runs to every member, then re-evaluate local failover — an owner whose beats
     * expired fails its opted-in modules over to this phone's shared copies, and one that answers
     * stops them again. [Sync.applyFailover] is a no-op when nothing changed.
     */
    private fun heartbeatTick() {
        Cluster.instance?.sendHeartbeat(ownedRunningIds())
        Sync.applyFailover(this)
    }

    /** The modules this phone owns in the registry and runs right now — the heartbeat body. */
    private fun ownedRunningIds(): Set<String> {
        val self = Sync.selfId()
        if (self.isEmpty()) return emptySet()
        val cfg = Config(this)
        val owned = Sync.store(this).get().records.values.filter { it.owner == self }.map { it.module }.toSet()
        if (owned.isEmpty()) return emptySet()
        val daemons = supervisor?.daemons.orEmpty()
        return buildSet {
            for (app in Apps(this@ServerService, Paths(this@ServerService)).catalog) {
                if (app.id !in owned || cfg.isDisabled(app.id)) continue
                val ds = app.serviceNames.mapNotNull { name -> daemons.firstOrNull { it.spec.name == name } }
                if (ds.any { it.state == Supervisor.State.RUNNING || it.state == Supervisor.State.STARTING }) add(app.id)
            }
        }
    }

    /** Forgets [app]'s saved Tailscale Serve/Funnel/Service route; returns whether there was one. */
    private fun removeTailscaleRoute(app: AppDef): Boolean {
        val cfg = Config(this)
        val savedRoutes = TailscaleServeCore.parseRoutes(cfg.tailscaleAppRoutes)
        if (savedRoutes.none { it.app == app.id }) return false
        val kept = savedRoutes.filter { it.app != app.id }
        cfg.tailscaleAppRoutes = TailscaleServeCore.routesJson(kept)
        // Forget approvals for Services the app no longer publishes.
        cfg.tailscaleServiceApprovals = TailscaleServiceCore.pruneApprovals(
            cfg.tailscaleServiceApprovals, kept.mapNotNull { it.service }.toSet(),
        )
        return true
    }

    private fun applyTailscaleAsync(paths: Paths) {
        val cfg = Config(this)
        if (cfg.tailscaleEnabled) Thread({ runCatching { Tailscale(paths, cfg).apply() } }, "tailscale-up").apply { isDaemon = true; start() }
    }

    /**
     * Clearing an app with a first-run login resets it to "no admin yet", so its Tailscale route
     * must go too: otherwise the first visitor on the tailnet or internet could claim the admin.
     */
    private fun dropTailscaleRoute(app: AppDef, paths: Paths) {
        if (removeTailscaleRoute(app)) {
            Jobs.line("Removed the Tailscale route for ${app.name}; publish it again after creating its login")
            applyTailscaleAsync(paths)
        }
    }

    private fun refreshAlpine(paths: Paths, alpine: Alpine) {
        if (!alpine.installed) return
        alpine.refresh()
        val apps = Apps(this, paths)
        for (app in apps.installed()) for (key in app.images.keys) {
            apps.imageDir(app, key).takeIf { it.isDirectory }?.let(alpine::prepareRootfs)
        }
    }

    private fun reconcileNow(forceRestart: Set<String> = emptySet()) {
        if (stopping) return
        try {
            reconcileSupervisor(forceRestart)
        } catch (e: Exception) {
            Jobs.line("Service reconcile failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun reconcileSync(forceRestart: Set<String> = emptySet()) = submitWorkerSync {
        if (!stopping) reconcileSupervisor(forceRestart)
    }

    private fun removeDaemonsSync(names: Collection<String>) = submitWorkerSync {
        supervisor?.remove(names)
    }

    private fun submitWorkerSync(block: () -> Unit) {
        check(Thread.currentThread() !== workerThread) {
            "reconcileSync/removeDaemonsSync must not run on the worker thread"
        }
        try {
            worker.submit(block).get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Exception ?: e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while updating services", e)
        }
    }

    private fun reconcileSupervisor(forceRestart: Set<String> = emptySet()) {
        val sv = supervisor
        if (sv == null) {
            startSupervisor()
            return
        }
        val paths = Paths(this)
        val alpine = Alpine(this, paths)
        refreshAlpine(paths, alpine)
        val cfg = Config(this)
        val desired = Services.enabled(this, paths, cfg, skipAppIds = PausedApps.snapshot())
        val plan = sv.reconcile(desired, forceRestart, Services.startWaits(this, paths, cfg, skipAppIds = PausedApps.snapshot()))
        Root.get(this).refresh()
        Ethernet.get(this).startAuto()
        if (cfg.tailscaleEnabled && plan.toStart.any { it.name == "tailscaled" }) {
            Thread({ runCatching { Tailscale(paths, cfg).apply() } }, "tailscale-up").apply { isDaemon = true; start() }
        }
    }

    /** True from starting the module update check for a due window until its result is used (scheduler thread only). */
    private var autoModulesChecking = false

    /** Once a minute: the automatic module update window. Failures are logged, never thrown. */
    private fun autoUpdateTick() {
        runCatching { autoUpdateModules() }
            .onFailure { autoModulesChecking = false; Jobs.line("Module auto-update: ${it.message ?: it.javaClass.simpleName}") }
    }

    /**
     * "Update modules automatically": inside the user's window, once per day, run the normal update
     * check and, if installed modules are outdated, the same "Update all" job the dashboard starts
     * ([updateAll], so it runs on [installer] with [Jobs] and the restart grouping of
     * [SupervisorCore.updateRestartGroup]). It waits while a job runs or the server is stopped.
     */
    private fun autoUpdateModules() {
        val cfg = Config(this)
        val day = AutoUpdateCore.dueDay(java.time.ZonedDateTime.now(), cfg.modulesAutoUpdate, cfg.modulesAutoLastDay)
        if (day == null) { autoModulesChecking = false; return }
        if (!running || Jobs.running) return
        if (!autoModulesChecking) {
            AppUpdates.maybeCheckAsync(this, force = true)
            autoModulesChecking = true
        }
        if (AppUpdates.checking) return
        autoModulesChecking = false
        cfg.modulesAutoLastDay = day.toString()
        val paths = Paths(this)
        val alpine = Alpine(this, paths)
        val eligible = AppUpdates.eligibleApps(this, Apps(this, paths), alpine)
        val ids = AppUpdatesCore.selectUpdateAllIds(
            AutoUpdateCore.idsToUpdate(eligible.map { it.id to it.update.kind }, alpine.migrationPending()), null,
        )
        if (eligible.size > ids.size) Jobs.line("Module auto-update: skipped Alpine package updates until you confirm the Alpine upgrade in the dashboard")
        if (ids.isEmpty()) {
            Jobs.line("Module auto-update: checked, nothing to update")
        } else {
            Jobs.line("Module auto-update: updating ${ids.size} module${if (ids.size == 1) "" else "s"}")
            updateAll(this, ids)
        }
    }

    private fun runJob(id: String?, action: String, deleteData: Boolean, deleteLibrary: Boolean, deleteCluster: Boolean = false) {
        val paths = Paths(this)
        val apps = Apps(this, paths)
        val app = apps.catalog.firstOrNull { it.id == id } ?: return
        val alpine = Alpine(this, paths)
        val install = action == ACTION_INSTALL
        Jobs.begin(
            when (action) {
                ACTION_INSTALL -> "Installing "
                ACTION_CLEAR -> "Clearing data of "
                ACTION_UPDATE -> "Updating "
                else -> "Removing "
            } + app.name,
            app.name,
        )
        var restartServices: Set<String> = app.serviceNames.toSet()
        val error = try {
            if (action == ACTION_CLEAR) {
                if (!apps.isInstalled(app)) throw java.io.IOException("${app.name} isn't installed")
                withAppStopped(app) {
                    wipe(app, apps, alpine, deleteLibrary)
                    // The read-only standby copy is a separate folder (appdata/cluster-<owner-id>/);
                    // clearing it just makes Syncthing fetch the owner's version again.
                    if (deleteCluster) {
                        val owner = Sync.ownedElsewhere(this)[app.id]
                        if (owner == null) Jobs.line("No cluster copy of ${app.name} to clear")
                        else {
                            val dir = apps.clusterDir(owner, app)
                            Jobs.line("Deleting the read-only cluster copy of ${app.name} (${dir.path})")
                            dir.deleteRecursively()
                        }
                    }
                    // Recreates the default settings the install script writes.
                    val rc = alpine.run(app.install, Jobs::line, progress = true)
                    if (rc == 0) null else "install script exited with $rc"
                }.also { if (app.authSetup != null) dropTailscaleRoute(app, paths) }
            } else if (action == ACTION_UPDATE) {
                if (!apps.isInstalled(app)) throw java.io.IOException("${app.name} isn't installed")
                // Single-app apk upgrades upgrade every apk package on disk and refresh global update
                // state, so group sibling apk apps here just like Update all does.
                val apkUpgrade = app.update.kind == "apk"
                val group = SupervisorCore.updateRestartGroup(
                    apps.installed().map { SupervisorCore.AppGroupInfo(it.id, it.serviceNames, it.update.kind) },
                    setOf(app.id),
                    apkUpgraded = apkUpgrade,
                )
                restartServices = group.serviceNames.toSet()
                // Stop affected apps first: packages and images are replaced under them. They stay
                // installed throughout, even if the update fails half way or Android kills the app.
                withAppsStopped(group.appIds, group.serviceNames) {
                    // Root-owned files from an earlier chroot run would block replacing the
                    // packages and images underneath: hand them back while everything is stopped.
                    if (!RootChroot.returnFilesToApp(this)) Jobs.line("Could not hand root-owned files back to the app; the update may fail")
                    alpine.ensure(Jobs::line)
                    if (apkUpgrade) {
                        Jobs.line("Upgrading Alpine packages")
                        val rc = alpine.upgradePackages(Jobs::line)
                        if (rc != 0) throw java.io.IOException("apk upgrade exited with $rc")
                    }
                    installApp(app, apps, alpine, paths)
                }
            } else if (install) {
                installApp(app, apps, alpine, paths)
            } else {
                // Stop it before deleting its files.
                apps.markInstalled(app, false)
                val routeRemoved = removeTailscaleRoute(app)
                reconcileSync()
                if (routeRemoved) applyTailscaleAsync(paths)
                // A chroot daemon wrote files as real root; the app's uid cannot delete them (nor
                // anything inside root-owned folders), so hand them back before the uninstall runs.
                if (!RootChroot.returnFilesToApp(this)) Jobs.line("Could not hand root-owned files back to the app; removing ${app.name} may fail")
                val rc = alpine.run(app.uninstall, Jobs::line)
                // Images are just programs; the app's data lives in appdata/ and is kept.
                for (key in app.images.keys) alpine.removeGuestHost(apps.imageDir(app, key))
                if (deleteData) wipe(app, apps, alpine, deleteLibrary)
                if (rc == 0) null else "uninstall script exited with $rc"
            }
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
        Jobs.finish(error)
        if (apps.isInstalled(app) && (install || action == ACTION_CLEAR || action == ACTION_UPDATE)) {
            worker.execute { reconcileNow(forceRestart = restartServices) }
        }
        when (action) {
            ACTION_UPDATE -> {
                AppUpdates.invalidate()
                AppUpdates.maybeCheckAsync(this, force = true)
            }
            ACTION_INSTALL, ACTION_UNINSTALL, ACTION_CLEAR -> AppUpdates.invalidate(app.id)
        }
    }

    /**
     * Runs [block] with only [app]'s services stopped; the rest of the server keeps running.
     * [PausedApps] keeps a relaunch in the meantime from starting them again.
     */
    private fun <T> withAppStopped(app: AppDef, block: () -> T): T =
        withAppsStopped(listOf(app.id), app.serviceNames, block)

    private fun <T> withAppsStopped(
        appIds: Collection<String>,
        serviceNames: Collection<String>,
        block: () -> T,
    ): T = PausedApps.during(appIds) {
        removeDaemonsSync(serviceNames)
        block()
    }

    /** Exports [module]; its own services are stopped only while its `.tar.gz` is written, and always started again. */
    private fun runExportJob(module: String, library: Boolean, programs: Boolean, destination: String) {
        val app = Apps(this, Paths(this)).catalog.firstOrNull { it.id == module } ?: return
        ExportImport(this).export(app, library, programs, destination, pauseOnly())
    }

    /** Imports a `.tar.gz` into [module]; its own services are stopped only while its data is replaced. */
    private fun runImportJob(module: String, file: String, staged: Boolean) {
        val cfg = Config(this)
        ExportImport(this).importFrom(module, java.io.File(file), staged, pauseOnly(),
            install = { app ->
                val paths = Paths(this)
                installApp(app, Apps(this, paths), Alpine(this, paths), paths)?.let { throw java.io.IOException(it) }
                // Off while the data is put in place, so it never starts on a fresh install's defaults.
                cfg.setDisabled(app.id, true)
                reconcileSync()
            },
            enable = { app -> cfg.setDisabled(app.id, false); reconcileSync() })
    }

    /** Runs a block with only that module's services stopped, and starts them again however it ends; a module turned off stays off. */
    private fun pauseOnly(): (AppDef, () -> Unit) -> Unit {
        val cfg = Config(this)
        return { app, block ->
            if (cfg.isDisabled(app.id)) block()
            else try {
                withAppStopped(app, block)
            } finally {
                runCatching { reconcileSync() }.onFailure { Jobs.line("Couldn't restart ${app.name}: ${it.message ?: it.javaClass.simpleName}") }
            }
        }
    }

    private fun runMinecraftVersionJob(version: String) {
        val paths = Paths(this)
        val apps = Apps(this, paths)
        val app = apps.catalog.firstOrNull { it.id == "minecraft" } ?: return
        val alpine = Alpine(this, paths)
        Jobs.begin("Switching Minecraft to Paper $version")
        val error = try {
            if (!apps.isInstalled(app)) throw java.io.IOException("${app.name} isn't installed")
            Jobs.step("Resolving Paper $version")
            val build = MinecraftPaper.resolveLatestBuild(version)
            Jobs.line("Resolved Paper ${build.stamp} (Java ${build.javaMajor})")
            Jobs.step("Installing Java ${build.javaMajor} and Paper ${build.stamp}")
            alpine.ensure(Jobs::line)
            val rc = alpine.run(MinecraftCore.installBuildScript(build), Jobs::line)
            if (rc != 0) throw java.io.IOException("Paper install exited with $rc")
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
        Jobs.finish(error)
        if (error == null && apps.isInstalled(app) && !Config(this).isDisabled(app.id)) {
            supervisor?.daemons?.filter { it.spec.name in app.serviceNames }?.forEach { it.restart() }
        }
    }

    /** Updates [requestedIds] one by one, stopping and restarting only the affected group of apps. */
    private fun runUpdateAllJob(requestedIds: List<String>) {
        val paths = Paths(this)
        val apps = Apps(this, paths)
        val requested = requestedIds.toSet()
        val installed = apps.installed()
        val targets = installed.filter { it.id in requested }
        if (targets.isEmpty()) return
        val alpine = Alpine(this, paths)
        Jobs.begin("Updating ${targets.size} app${if (targets.size == 1) "" else "s"}")
        val succeeded = mutableListOf<String>()
        val failed = mutableListOf<Pair<String, String>>()
        val apkUpgrade = targets.any { it.update.kind == "apk" }
        val group = SupervisorCore.updateRestartGroup(
            installed.map { SupervisorCore.AppGroupInfo(it.id, it.serviceNames, it.update.kind) },
            targets.map { it.id }.toSet(),
            apkUpgraded = apkUpgrade,
        )
        // They stay installed throughout; only the affected group's services are held stopped.
        PausedApps.during(group.appIds) {
            try {
                removeDaemonsSync(group.serviceNames)
                var apkUpgradeError: String? = null
                if (apkUpgrade) {
                    Jobs.line("Upgrading Alpine packages")
                    try {
                        alpine.ensure(Jobs::line)
                        val rc = alpine.upgradePackages(Jobs::line)
                        if (rc != 0) apkUpgradeError = "apk upgrade exited with $rc"
                    } catch (e: Exception) {
                        apkUpgradeError = e.message ?: e.toString()
                    }
                }
                targets.forEachIndexed { index, app ->
                    Jobs.step("Updating (${index + 1}/${targets.size}): ${app.name}", app.name)
                    val err = if (app.update.kind == "apk" && apkUpgradeError != null) {
                        Jobs.line("Skipped ${app.name}: $apkUpgradeError")
                        apkUpgradeError
                    } else {
                        try {
                            installApp(app, apps, alpine, paths)
                        } catch (e: Exception) {
                            e.message ?: e.toString()
                        }
                    }
                    if (err == null) {
                        succeeded += app.name
                    } else {
                        Jobs.line("${app.name} failed: $err")
                        failed += app.name to err
                    }
                }
            } catch (e: Exception) {
                val msg = e.message ?: e.toString()
                for (app in targets) {
                    if (app.name !in succeeded && failed.none { it.first == app.name }) {
                        failed += app.name to msg
                    }
                }
            }
        }
        Jobs.finish(AppUpdatesCore.formatBatchSummary(targets.size, succeeded, failed))
        worker.execute { reconcileNow(forceRestart = group.serviceNames.toSet()) }
        AppUpdates.invalidate()
        AppUpdates.maybeCheckAsync(this, force = true)
    }

    /** Pulls [app]'s images and runs its install script; returns an error, or null. */
    private fun installApp(app: AppDef, apps: Apps, alpine: Alpine, paths: Paths): String? {
        val arch = Oci.archFor(paths.libDir)
        if (app.arches.isNotEmpty() && arch !in app.arches) {
            throw java.io.IOException("${app.name} isn't available for this phone's CPU ($arch)")
        }
        alpine.ensure(Jobs::line)
        for ((key, ref) in app.images) {
            val dir = apps.imageDir(app, key)
            if (Oci.isUpToDate(dir, ref)) {
                Jobs.line("$ref already up to date")
            } else {
                Jobs.clearProgress()
                Oci(arch, zstd = { input -> alpineZstdStream(alpine, input) })
                    .pull(ref, dir, Jobs::line) { done, total -> Jobs.reportBytes(done, total) }
                Jobs.clearProgress()
            }
            alpine.prepareRootfs(dir)
        }
        val rc = alpine.run(app.install, Jobs::line, progress = true)
        if (rc == 0) apps.markInstalled(app, true)
        return if (rc == 0) null else "install script exited with $rc"
    }

    /** Streams a zstd-compressed layer through Alpine's `zstd -dc` without closing [input]. */
    private fun alpineZstdStream(alpine: Alpine, input: InputStream): InputStream {
        if (!File(alpine.root, "usr/bin/zstd").exists()) {
            val rc = alpine.run("apk add --no-cache zstd", Jobs::line, progress = true)
            if (rc != 0) throw IOException("apk add zstd exited with $rc")
        }
        val pb = ProcessBuilder(alpine.command(listOf("/usr/bin/zstd", "-dc")))
            .directory(alpine.root)
        pb.environment().putAll(alpine.processEnv())
        val process = pb.start()
        val pumpError = AtomicReference<IOException?>(null)
        val pump = Thread({
            try {
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    process.outputStream.write(buf, 0, n)
                }
            } catch (e: IOException) {
                pumpError.set(e)
            } finally {
                runCatching { process.outputStream.close() }
            }
        }, "oci-zstd-in").apply { isDaemon = true; start() }
        val stderr = StringBuilder()
        val errReader = Thread({
            runCatching {
                val buf = ByteArray(1024)
                while (true) {
                    val n = process.errorStream.read(buf)
                    if (n < 0) break
                    if (stderr.length < 8192) stderr.append(String(buf, 0, n, Charsets.UTF_8))
                }
            }
        }, "oci-zstd-err").apply { isDaemon = true; start() }
        return object : FilterInputStream(process.inputStream) {
            private var closed = false
            override fun close() {
                if (closed) return
                closed = true
                // Drain trailing tar padding so zstd exits cleanly rather than hitting SIGPIPE.
                val discard = ByteArray(1 shl 14)
                runCatching { while (`in`.read(discard) >= 0) Unit }
                runCatching { super.close() }
                pump.join()
                errReader.join()
                val rc = process.waitFor()
                if (rc != 0) {
                    val detail = stderr.toString().trim()
                    throw IOException(if (detail.isEmpty()) "zstd exited with $rc" else "zstd exited with $rc: $detail")
                }
                pumpError.get()?.let { throw it }
            }
        }
    }

    /**
     * Copies app [id] from cluster member [from]: installs it here if needed and copies the
     * picked parts straight from that phone — its settings and database with [data], its library
     * with [library], and its container image when both phones share the CPU and [image] is on.
     * The source phone keeps running its own copy: stopping or removing it there is the user's
     * manual step, never part of a copy.
     */
    private fun runCopyApp(id: String, from: String, library: Boolean, data: Boolean, image: Boolean) {
        val paths = Paths(this)
        val apps = Apps(this, paths)
        val app = apps.catalog.firstOrNull { it.id == id } ?: return
        val alpine = Alpine(this, paths)
        val cfg = Config(this)
        val cluster = Cluster.instance
        val src = cluster?.state?.peer(from)
        Jobs.begin("Copying ${app.name} from ${src?.name ?: "another phone"}", app.name)
        val error = try {
            if (cluster == null || src == null) throw java.io.IOException("That phone left the cluster")
            fun call(method: String, path: String, body: org.json.JSONObject? = null): org.json.JSONObject {
                val (status, o) = cluster.peerJson(src, method, path, body)
                if (status != 200) throw java.io.IOException(o.optString("error", "${src.name} answered $status"))
                return o
            }
            val size = call("GET", "/api/modules/${app.id}/export?size=1&library=${if (library) 1 else 0}")
            val bytes = size.optLong("bytes")
            val libraryBytes = if (library) size.optLong("libraryBytes") else 0
            val imageBytes = size.optLong("imageBytes")
            // Copy the pulled container images instead of downloading them again — but only when
            // the user picked the image and both phones run the same CPU; an image pulled for
            // another architecture is useless here. An older source phone reports no arch, which
            // safely means "download".
            val copyImages = app.images.isNotEmpty() && image && size.optString("arch") == Oci.archFor(paths.libDir)
            Jobs.line("${app.name} has ${mb(bytes)} of settings and data" +
                (if (library) " and ${mb(libraryBytes)} in its library" else "") +
                (if (copyImages) " and ${mb(imageBytes)} in its container image" else "") +
                if (data) "" else " — its data stays there: this copy starts fresh")
            val want = (if (data) bytes else 0L) + (if (copyImages) imageBytes else 0L)
            val room = paths.root.usableSpace - (256L shl 20)
            val libRoom = apps.libraryDir(app, cfg, alpine)?.let { generateSequence(it) { f -> f.parentFile }.firstOrNull(File::exists)?.usableSpace }
            if (want + (if (libRoom == null) libraryBytes else 0) > room) throw java.io.IOException("Not enough space here: needs ${mb(want + (if (libRoom == null) libraryBytes else 0))}, ${mb(room)} free")
            if (libRoom != null && libraryBytes > libRoom) throw java.io.IOException("Not enough space for the library here: needs ${mb(libraryBytes)}, ${mb(libRoom)} free")
            if (image && app.images.isNotEmpty() && !copyImages) Jobs.line("The phones' CPUs differ; downloading the container image here instead of copying it")

            if (!copyImages && !apps.isInstalled(app)) {
                Jobs.line("Installing ${app.name} on this phone first")
                installApp(app, apps, alpine, paths)?.let { throw java.io.IOException(it) }
            }
            // Off here too, so the copy doesn't race the fresh install.
            cfg.setDisabled(app.id, true)
            reconcileSync()

            // Streams one archive from the source, retrying while it answers 409 (the module is
            // still stopping there). Its own deadline: a slow stop must not eat the retry window.
            fun streamArchive(query: String, roots: List<AppArchive.Root>, total: Long, onOpen: () -> Unit = {}) {
                val streamDeadline = System.currentTimeMillis() + 120_000
                var shown = 0L
                while (true) {
                    val res = cluster.peerStream(src, "/api/modules/${app.id}/export?$query")
                    try {
                        if (res.status == 409 && System.currentTimeMillis() < streamDeadline) {
                            res.close()
                            Thread.sleep(1000)
                            continue
                        }
                        if (res.status != 200) throw java.io.IOException(try { org.json.JSONObject(res.text()).optString("error") } catch (_: Exception) { "" }.ifEmpty { "${src.name} answered ${res.status}" })
                        onOpen()
                        AppArchive.read(roots, res.body, foldersOnly = true) { done ->
                            Jobs.reportBytes(done, total.takeIf { it > 0 }, JobProgressCore.PHASE_COPY)
                            if (done - shown >= maxOf(total / 20, 32L shl 20)) { shown = done; Jobs.line("  ${mb(done)} of ${mb(total)}") }
                        }
                        return
                    } finally {
                        res.close()
                    }
                }
            }

            if (copyImages) {
                // An image pulled here before would race the copy (and a stale one would make
                // Oci.isUpToDate lie); clear it first. Root-owned files from a chroot run cannot
                // be deleted by the app's uid: hand them back, as when clearing data.
                for (key in app.images.keys) {
                    val dir = apps.imageDir(app, key)
                    if (dir.exists() && !dir.deleteRecursively()) {
                        RootChroot.returnFilesToApp(this)
                        dir.deleteRecursively()
                    }
                    if (dir.exists()) throw java.io.IOException("Could not clear this phone's old ${app.name} image")
                }
                Jobs.line("Copying the container image from ${src.name}…")
                val failed = runCatching { streamArchive("images=1", apps.imageRoots(app), imageBytes) }.exceptionOrNull()
                if (failed == null) {
                    // The copied resolv.conf is the source phone's; refresh it for this one.
                    for (key in app.images.keys) alpine.prepareRootfs(apps.imageDir(app, key))
                    Jobs.line("Container image copied from ${src.name} — nothing to download")
                } else {
                    // Never keep a half-written image: drop it so the install below pulls a fresh one.
                    for (key in app.images.keys) apps.imageDir(app, key).deleteRecursively()
                    Jobs.line("Copying the image failed (${failed.message}); downloading it here instead")
                }
            }
            if (!apps.isInstalled(app)) {
                Jobs.line("Installing ${app.name} on this phone")
                installApp(app, apps, alpine, paths)?.let { throw java.io.IOException(it) }
            }

            if (data) {
                Jobs.line("Copying from ${src.name}…")
                val roots = apps.archiveRoots(app, cfg, alpine, library)
                val total = bytes + libraryBytes
                streamArchive("library=${if (library) 1 else 0}", roots, total) {
                    // Replace this phone's settings and database; a library is merged, never emptied.
                    for (p in app.data) alpine.removeGuest(p)
                    val lib = apps.libraryDir(app, cfg, alpine)?.canonicalFile
                    apps.dataDir(app).listFiles().orEmpty().filter { lib == null || it.canonicalFile != lib }.forEach(alpine::removeGuestHost)
                }
                Jobs.line("Copied ${mb(total)}")
            }

            cfg.setDisabled(app.id, false)
            reconcileSync()
            Jobs.line("${app.name} now runs on this phone — the old phone is left exactly as you left it")
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
        Jobs.finish(error)
    }

    private fun mb(bytes: Long) = if (bytes >= 1L shl 30) "%.1f GB".format(bytes / 1073741824.0) else "${(bytes shr 20).coerceAtLeast(if (bytes > 0) 1 else 0)} MB"

    /**
     * Deletes [app]'s settings and database (in Alpine and in appdata/) and, with
     * [deleteLibrary], the contents of its library folder. The library folder itself stays, as
     * it may be one the user picked.
     */
    private fun wipe(app: AppDef, apps: Apps, alpine: Alpine, deleteLibrary: Boolean) {
        // Root-owned files from a chroot run would block the deletion (and root-owned folders
        // cannot be emptied by the app's uid at all): hand them back first.
        if (!RootChroot.returnFilesToApp(this)) Jobs.line("Could not hand root-owned files back to the app; clearing ${app.name} may fail")
        val library = apps.libraryDir(app, Config(this), alpine)?.canonicalFile
        for (p in app.data) {
            Jobs.line("Deleting $p")
            alpine.removeGuest(p)
        }
        apps.dataDir(app).listFiles().orEmpty()
            .filter { library == null || it.canonicalFile != library }
            .forEach {
                Jobs.line("Deleting ${it.name}")
                alpine.removeGuestHost(it)
            }
        if (deleteLibrary && library != null && library.isDirectory) {
            val refused = LibraryDeleteCore.refuseWipe(library.path, Storage.volumes(this).map { it.root.path })
            if (refused != null) {
                Jobs.line("Kept the library: $refused")
                return
            }
            val sharing = apps.sharing(app).map { it.name }
            Jobs.line("Deleting everything in the library ${library.path}" + if (sharing.isEmpty()) "" else " (also used by ${sharing.joinToString(", ")})")
            library.listFiles().orEmpty().forEach(alpine::removeGuestHost)
        }
    }

    private fun shutdown() {
        val owned = ownedSupervisor ?: return
        try {
            Root.get(this).stop()
            owned.stop()
        } finally {
            ownedSupervisor = null
            if (supervisor === owned) supervisor = null
            // Daemons flush their own logs as they exit; this writes the job log's last lines.
            LogStore.flushAll()
        }
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Server", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Homedroid server running")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
