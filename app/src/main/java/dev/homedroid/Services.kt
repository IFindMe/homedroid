package dev.homedroid

import android.content.Context
import java.io.File

object Services {
    private const val WAIT_FOR_DIR =
        "[ -d \"\$1\" ] && [ -w \"\$1\" ] || " +
            "{ echo \"Storage \$1 is not available (card or drive removed?)\"; exit 1; }; shift; exec \"\$@\""

    /**
     * Checked on every (re)start, so an app whose card was removed waits for it to come back
     * instead of writing somewhere else.
     */
    private fun waitFor(dir: String?, command: List<String>) =
        if (dir == null) command else listOf("/system/bin/sh", "-c", WAIT_FOR_DIR, "sh", dir) + command

    /** One process of a multi-service app, in its image's rootfs or in Alpine. */
    private fun serviceSpec(
        ctx: Context, app: AppDef, svc: ServiceDef, apps: Apps, alpine: Alpine, p: Paths, storageDir: String?,
        procEnv: Map<String, String>, dataDir: File? = null,
    ): Spec {
        val rootfs = svc.image?.let { apps.imageDir(app, it) } ?: alpine.root
        val image = svc.image?.let { ImageConfig.read(rootfs) }
        val argv = (svc.run ?: image?.let { it.entrypoint + it.cmd }.orEmpty()) + svc.args
        val secret = if (svc.env.values.any { "{{secret}}" in it }) apps.secret(app) else ""
        val env = svc.env.mapValues { it.value.replace("{{secret}}", secret) }
        val binds = svc.binds.map { (host, guest) ->
            val path = when {
                host == "@storage" -> storageDir ?: File(dataDir ?: apps.dataDir(app), "storage").path
                host == "@helpers" -> alpine.helpersDir.path
                host.startsWith("@data/") -> File(dataDir ?: apps.dataDir(app), host.removePrefix("@data/")).path
                else -> host
            }
            File(path).mkdirs()
            path to guest
        }
        val usesStorage = svc.binds.any { it.first == "@storage" }
        val name = "${app.id}-${svc.name}"
        val workdir = image?.workdir ?: "/root"
        val baseEnv = image?.env ?: Alpine.BASE_ENV
        // A container-image daemon runs in the chroot of its unpacked image when the feature is on
        // (real root — that is what lets wg-easy create the WireGuard interface); otherwise, and
        // whenever the launcher can't be put in place, exactly the proot command. Alpine daemons
        // keep going through [Alpine.daemonCommand], which makes the same decision for them.
        val command = if (rootfs != alpine.root && RootChroot.wantsImage(ctx, name, svc.sysvipc)) {
            RootChroot.launchImageCommand(ctx, p, name, rootfs, argv, env, binds, workdir, baseEnv)
                ?: alpine.command(argv, env, binds, rootfs, workdir, baseEnv, svc.sysvipc)
        } else {
            alpine.daemonCommand(name, argv, env, binds, rootfs, workdir, baseEnv, svc.sysvipc)
        }
        return Spec(name, waitFor(storageDir.takeIf { usesStorage }, command), procEnv)
    }

    /**
     * What each running app daemon waits for before its first start: the ports of the modules it starts after
     * (catalog `after` plus the user's choice) that are installed, on and supervised. Kept out of [Spec] so
     * restarting or toggling a dependency never restarts its dependents.
     */
    fun startWaits(ctx: Context, p: Paths, c: Config, skipAppIds: Set<String> = emptySet()): Map<String, List<StartOrderCore.Wait>> {
        if (!Alpine(ctx, p).installed) return emptyMap()
        val apps = Apps(ctx, p)
        val known = apps.catalog.map { it.id }.toSet()
        val catalog = apps.catalog.associate { it.id to it.after }
        val user = known.associateWith { c.startAfter(it) }.filterValues { it.isNotEmpty() }
        // The same standby filter as [enabled]: a module held as a read-only copy here must not be
        // waited for here, or its dependents would wait on a port that never opens. A failover
        // replica is the exception — it runs here, so its dependents wait for it here too.
        val owned = Sync.standby(ctx)
        val failover = Sync.failoverDesired(ctx)
        val running = apps.installed().filterNot { c.isDisabled(it.id) || it.id in skipAppIds || (it.id in owned && it.id !in failover) }
        return StartOrderCore.waits(
            StartOrderCore.effective(catalog, user, known),
            running.associate { it.id to it.serviceNames },
            apps.catalog.associate { it.id to it.port },
        )
    }

    /**
     * One instance cluster-wide (docs/design/sync.md): a module the ownership registry gives to
     * another phone is not in the desired list here — it stays stopped, and a log line says which
     * phone owns it and that moving it is a Sync takeover. The filter reads the local registry
     * file, so it works from the first reconcile after a boot; an empty registry (no cluster, or
     * nothing claimed yet) changes nothing.
     */
    @Volatile private var lastOwnedLogged: Map<String, String> = emptyMap()

    private fun logForeignOwned(apps: Apps, owned: Map<String, String>) {
        if (owned == lastOwnedLogged) return
        val names = apps.catalog.associate { it.id to it.name }
        for ((id, owner) in owned) {
            if (id in lastOwnedLogged) continue
            Jobs.line("${names[id] ?: id} belongs to ${Sync.ownerName(owner)} in the cluster — this phone holds its read-only standby copy and does not run it.")
        }
        lastOwnedLogged = owned
    }

    fun enabled(ctx: Context, p: Paths, c: Config, skipAppIds: Set<String> = emptySet()): List<Spec> = buildList {
        add(
            Spec(
                "terminal", listOf(
                    p.exe("terminal"),
                    "-listen", "127.0.0.1:${Terminal.port()}",
                    "-home", p.home.path,
                ) + LogStoreCore.sessionLogArgs(p.sessionLog.path, c.memoryOnlyLogs),
                mapOf("HOMEDROID_TERMINAL_TOKEN" to Terminal.token),
            )
        )
        val alpine = Alpine(ctx, p)
        val apps = Apps(ctx, p)
        val owned = Sync.standby(ctx)
        // Failover (SyncCore.failoverRun): an opted-in module whose owner is gone or not running
        // runs here on the owner's synced copy — the one exception to the standby filter below.
        val failover = Sync.failoverDesired(ctx)
        val failoverOwners = owned.filterKeys { it in failover }
        logForeignOwned(apps, owned - failover)
        val running = apps.installed().filterNot { c.isDisabled(it.id) || it.id in skipAppIds || (it.id in owned && it.id !in failover) }
        if (c.tailscaleEnabled) add(Tailscale(p, c).spec(TailscaleDnsCore.portMap(
            adguard = running.any { it.id == "adguard" },
            pihole = running.any { it.id == "pihole" },
            // The same decision the daemon launcher makes for Pi-hole: chroot root feature on and
            // Alpine installed → it binds the real 53, so the DNS bridge needs no port map.
            piholeOn53 = alpine.installed && RootChroot.wants(ctx, "pihole", true, false),
        )))
        // The hidden Syncthing of cluster sync (docs/design/sync.md): infrastructure like
        // tailscaled and Alpine, not a catalog module — exempt from the one-instance rule, and
        // running while at least one module is selected for sync.
        if (SyncCore.engineDesired(Sync.selected(ctx).size)) add(SyncEngine(p).spec())
        if (alpine.installed) {
            val procEnv = alpine.processEnv()
            for (app in running) {
                // An app that only works with the chroot feature (its daemon needs real root, e.g. to
                // create a kernel interface) never starts under proot, where it would only fail in a
                // restart loop: it stays stopped until the feature is on, and the log says why.
                if (app.requiresChroot) {
                    val sysvipc = app.services.associate { "${app.id}-${it.name}" to it.sysvipc }
                    if (app.serviceNames.any { !RootChroot.wantsImage(ctx, it, sysvipc[it] ?: false) }) {
                        Jobs.line(
                            if (RootChroot.active(ctx))
                                "${app.name} keeps failing to start in the chroot on this phone, so it stays stopped — it does not run under proot. Retry the chroot feature under Settings → Root, or restart the server."
                            else
                                "${app.name} needs the chroot root feature (real root): enable it under Settings → Root, then start the module again. It does not run under proot."
                        )
                        continue
                    }
                }
                val dir = app.storagePath?.let { c.storageDir(app) }
                // A failover replica runs on the owner's synced copy (appdata/cluster-<owner>/),
                // so its @data binds point there instead of this phone's own local folder. The
                // secret stays local: it is this phone's credential, not part of the shared data.
                val dataDir = failoverOwners[app.id]?.let { apps.clusterDir(it, app) }
                if (app.services.isEmpty()) {
                    val binds = if (dir != null) listOf(dir to app.storagePath!!) else emptyList()
                    add(Spec(app.id, waitFor(dir, alpine.daemonCommand(app.id, app.run, app.env, binds)), procEnv))
                } else {
                    for (svc in app.services) add(serviceSpec(ctx, app, svc, apps, alpine, p, dir, procEnv, dataDir))
                }
            }
        }
    }
}
