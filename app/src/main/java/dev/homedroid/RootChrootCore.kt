package dev.homedroid

/**
 * Decisions and text for the experimental "chroot" root feature, free of Android so they can be tested.
 *
 * With root, supervised module daemons can run in a real `chroot` instead of through proot (whose
 * ptrace makes I/O slow): Alpine daemons in the Alpine rootfs, and container-image daemons in
 * their unpacked image. The daemons then run as real root: that is the trade-off, which is why
 * the switch is opt-in and labelled experimental. proot stays the default and the fallback, and
 * everything that is not a supervised module daemon (the user's shell and terminal, installs and
 * `apk` runs, network tools) stays on proot.
 *
 * The launcher is `assets/chroot-launcher.sh`; this file builds the command that runs it.
 */
object RootChrootCore {
    /** Folder under the app's files dir for the launcher and the pid files. Created by the app, so it stays app-owned. */
    const val DIR = "run/chroot"
    const val LAUNCHER_FILE = "launcher.sh"
    const val PROBE_DIR = "probe"
    /** Present while the last probe passed; lets the next start use chroot at once instead of starting under proot first. */
    const val READY_FILE = "ready"

    /**
     * Root runs the launcher from here, not from the app's files: anything running as the app (proot modules,
     * the terminal user) can write the app's files, and must never be able to change what root executes.
     * /data/adb is root-only on Magisk, KernelSU and APatch. The pid files live beside the launcher.
     */
    const val ROOT_HOME = "/data/adb/homedroid"

    fun validPackage(pkg: String) = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(pkg)

    /** The launcher root runs: root-owned, outside anything the app can write. */
    fun rootLauncherPath(pkg: String): String {
        require(validPackage(pkg)) { "bad package name" }
        return "$ROOT_HOME/$pkg/$DIR/$LAUNCHER_FILE"
    }

    /**
     * Copies the app's launcher to [rootPath] as root, but only if its SHA-256 is [sha256] (the APK's own asset):
     * a copy the app's files hold may have been changed by a module. Root-owned and private when done.
     */
    fun installCommand(appCopy: String, rootPath: String, sha256: String): String {
        require(Regex("[0-9a-f]{64}").matches(sha256)) { "bad hash" }
        val dst = RootCore.quote(rootPath)
        val tmp = RootCore.quote("$rootPath.new")
        val home = RootCore.quote(rootPath.substringBeforeLast("/$DIR/"))
        return "d=\$(dirname $dst)\n" +
            "mkdir -p \"\$d\" && chown -R 0:0 $home && chmod -R go-rwx $home || exit 1\n" +
            "[ -f $dst ] && [ \"\$(sha256sum $dst | cut -d' ' -f1)\" = $sha256 ] && exit 0\n" +
            "rm -f $tmp; cp ${RootCore.quote(appCopy)} $tmp &&\n" +
            "[ \"\$(sha256sum $tmp | cut -d' ' -f1)\" = $sha256 ] && chmod 700 $tmp && mv -f $tmp $dst ||\n" +
            "{ rm -f $tmp; echo 'The launcher copy did not match the app'; exit 1; }\n"
    }

    /** A command line that runs the launcher always contains this. */
    const val LAUNCHER_MARK = "/$DIR/$LAUNCHER_FILE"

    /** Launcher exit codes: the setup failed / the working directory is missing. Not exit codes of a module. */
    const val SETUP_FAILED = 111
    const val WORKDIR_FAILED = 112

    /** An exit sooner than this after the start is a failed launch rather than a module that ran and stopped. */
    const val FAST_EXIT_MS = 8_000L
    /** This many failed launches in a row make a daemon fall back to proot. */
    const val FALLBACK_AFTER = 3

    private val NAME = Regex("[A-Za-z0-9._-]{1,80}")

    fun validName(name: String) = NAME.matches(name)

    /**
     * Whether a daemon may run in the chroot: only in the Alpine rootfs and never with System V IPC,
     * which the kernel lacks and proot emulates.
     */
    fun eligible(alpineRootfs: Boolean, sysvipc: Boolean, name: String) = alpineRootfs && imageEligible(sysvipc, name)

    /**
     * Whether a daemon may run in the chroot regardless of which rootfs it uses (an Alpine one or an
     * unpacked image): never with System V IPC, which the kernel lacks and proot emulates.
     */
    fun imageEligible(sysvipc: Boolean, name: String) = !sysvipc && validName(name)

    /** Whether [command] runs the chroot launcher. */
    fun isChroot(command: List<String>) = command.any { it.contains(LAUNCHER_MARK) }

    /** One folder to make visible in the chroot. [required]: the launch fails without it; otherwise it is skipped. */
    data class Bind(val host: String, val guest: String, val required: Boolean)

    /**
     * The folders a chroot daemon sees, the ones proot gets from [Alpine.command]: the system folders,
     * Android's own userland (so bionic programs run), the library dir at its real path (the linker picks
     * its namespace from it), the storage volumes, and the module's own binds.
     * Duplicates (same guest path) are dropped; the first wins, so the module's binds can't shadow /proc.
     */
    fun binds(
        systemDirs: List<String>,
        androidDirs: List<String>,
        linkerConfig: String?,
        libDir: String,
        volumeRoots: List<String>,
        specBinds: List<Pair<String, String>>,
        shmDir: String? = null,
    ): List<Bind> {
        val all = buildList {
            for (d in systemDirs) add(Bind(d, d, true))
            // POSIX shared memory: the phone's /dev (bound above) has no shm, like proot gets a
            // writable /dev/shm from the app's own folder. Optional: a failure here must not stop
            // a daemon that never touches it.
            if (shmDir != null) add(Bind(shmDir, "/dev/shm", false))
            for (d in androidDirs) add(Bind(d, d, false))
            if (linkerConfig != null) add(Bind(linkerConfig, linkerConfig, false))
            add(Bind(libDir, libDir, false))
            for (v in volumeRoots) add(Bind(v, v, false))
            for ((host, guest) in specBinds) add(Bind(host, guest, true))
        }
        return all.distinctBy { it.guest }
    }

    /**
     * The rootfs's own path as the hard-link emulation recorded it. proot's --link2symlink leaves symlinks that hold the
     * absolute host path of the rootfs, so the chroot needs the rootfs mounted at that path inside itself. The canonical
     * path (/data/data/...) is what proot wrote; [given] (/data/user/0/...) is added in case it differs.
     */
    fun aliases(given: String, canonical: String): List<String> = listOf(canonical, given).distinct()

    /** The kernel interfaces every chrooted daemon needs, whatever the rootfs: the phone's own. */
    val KERNEL_MOUNTS = listOf("/dev", "/proc", "/sys")

    /**
     * The folders a container-image daemon sees: the kernel mounts (the image has its own complete
     * userland, so Android's and Alpine's userland are not bound in), the storage volumes and the
     * module's own binds. Same duplicate rule as [binds]: the first guest path wins.
     */
    fun imageBinds(volumeRoots: List<String>, specBinds: List<Pair<String, String>>, shmDir: String? = null): List<Bind> =
        (KERNEL_MOUNTS.map { Bind(it, it, true) } +
            listOfNotNull(shmDir?.let { Bind(it, "/dev/shm", false) }) +
            volumeRoots.map { Bind(it, it, false) } +
            specBinds.map { Bind(it.first, it.second, true) }).distinctBy { it.guest }

    /**
     * Whether [dir] holds proot's hard-link emulation leftovers (see `--link2symlink`): the real
     * files proot renames to `.l2s.*` and the symlinks pointing at them — the same pair the
     * launcher's probe looks for. Only then does a chroot need the rootfs bound at the symlinks'
     * absolute host paths; a freshly unpacked image has none, and binding the rootfs onto itself
     * there would only litter the image folder. Checked where the probe looks: `usr/bin`.
     */
    fun hasLink2Symlinks(dir: java.io.File): Boolean {
        val entries = java.io.File(dir, "usr/bin").listFiles() ?: return false
        return entries.any { entry ->
            entry.name.startsWith(".l2s.") ||
                runCatching { java.nio.file.Files.readSymbolicLink(entry.toPath()).toString() }.getOrNull()?.contains("/.l2s.") == true
        }
    }

    /**
     * argv for a supervised daemon: an app-side `sh` that `exec`s the user's `su`. Its pid is the su client's, and the
     * launcher is handed it so it can notice the app is gone ([WRAP] puts `$$` between [prefix] and [suffix]; it is a run-time
     * value, so the Spec stays the same on every build and only changes when a path or an argument does).
     */
    fun launchCommand(
        su: String,
        launcher: String,
        name: String,
        rootfs: String,
        workdir: String,
        aliases: List<String>,
        binds: List<Bind>,
        envAndArgv: List<String>,
    ): List<String> {
        val q = RootCore::quote
        val prefix = "exec unshare -m /system/bin/sh ${q(launcher)} ${q(name)}"
        val suffix = buildList {
            add(q(rootfs)); add(q(workdir))
            for (a in aliases) { add("-a"); add(q(a)) }
            for (b in binds) { add(if (b.required) "-b" else "-o"); add(q(b.host)); add(q(b.guest)) }
            add("--")
            for (e in envAndArgv) add(q(e))
        }.joinToString(" ")
        return listOf("/system/bin/sh", "-c", WRAP, su, prefix, suffix)
    }

    /** `$0` is su, `$1` the launcher command up to the watch pid, `$2` the rest. `$$` becomes the su client's pid after `exec`. */
    const val WRAP = "exec \"\$0\" -c \"\$1 \$\$ \$2\""

    fun launcherPath(filesDir: String) = "$filesDir/$DIR/$LAUNCHER_FILE"

    /** Shell command that signals the daemons named [names] ([signal] is TERM or KILL). */
    fun stopCommand(launcher: String, signal: String, names: Collection<String>): String =
        "/system/bin/sh ${RootCore.quote(launcher)} --stop $signal ${names.filter(::validName).joinToString(" ") { RootCore.quote(it) }}"

    /** Shell command that signals every recorded daemon whose name is not in [keep]. */
    fun sweepCommand(launcher: String, signal: String, keep: Collection<String>): String =
        "/system/bin/sh ${RootCore.quote(launcher)} --sweep $signal ${keep.filter(::validName).joinToString(" ") { RootCore.quote(it) }}"

    /** TERM, a grace period, then KILL, for the daemons in [names] (empty: every recorded daemon). */
    fun stopAllCommand(launcher: String, names: Collection<String>, graceSeconds: Int = 3): String {
        val (term, kill) = if (names.isEmpty()) sweepCommand(launcher, "TERM", emptyList()) to sweepCommand(launcher, "KILL", emptyList())
        else stopCommand(launcher, "TERM", names) to stopCommand(launcher, "KILL", names)
        return "$term\nsleep $graceSeconds\n$kill"
    }

    fun probeCommand(launcher: String, rootfs: String, probeDir: String, aliases: List<String>): String =
        "/system/bin/sh ${RootCore.quote(launcher)} --probe ${RootCore.quote(rootfs)} ${RootCore.quote(probeDir)} " +
            aliases.joinToString(" ") { RootCore.quote(it) }

    /**
     * Gives files a root daemon created back to the app. Only what is not owned by [uid] is touched, and `-xdev`
     * keeps `find` inside the one filesystem, so nothing mounted into the folders (storage volumes) is followed.
     * Needed because proot, running as the app, can't write files owned by root, and nor can the app delete them.
     */
    fun chownCommand(uid: Int, dirs: Collection<String>): String {
        val roots = dirs.joinToString(" ") { RootCore.quote(it) }
        // The context of the first folder is what the app's own files have (including its categories).
        val first = dirs.firstOrNull() ?: return "true"
        return "ctx=\$(ls -Zd ${RootCore.quote(first)} | cut -d' ' -f1)\n" +
            "find $roots -xdev ! -user $uid -exec sh -c 'chown -h $uid:$uid \"\$@\"; [ -n \"\$0\" ] && chcon -h \"\$0\" \"\$@\"' \"\$ctx\" {} +"
    }

    // ---- probe --------------------------------------------------------------------------------

    /** The launcher's `--probe` output: lines such as `ok chroot` or `fail links`. */
    class Probe(val ok: Boolean, val failed: String?, val links: String, val steps: List<String>)

    /** The steps in order; a probe passes when every one of them printed `ok`. */
    val PROBE_STEPS = listOf("tools", "rootfs", "private", "bind", "chroot", "links")

    fun parseProbe(output: String): Probe {
        val ok = mutableListOf<String>()
        var failed: String? = null
        var links = "unchecked"
        for (line in output.lines()) {
            val parts = line.trim().split(' ')
            if (parts.size != 2) continue
            when (parts[0]) {
                "ok" -> {
                    if (parts[1] == "nolinks") { ok += "links"; links = "none" } else ok += parts[1]
                    if (parts[1] == "links") links = "ok"
                }
                "fail" -> { if (failed == null) failed = parts[1]; if (parts[1] == "links") links = "broken" }
            }
        }
        if (failed == null) failed = PROBE_STEPS.firstOrNull { it !in ok }
        return Probe(failed == null, failed, links, ok)
    }

    // ---- when it runs -------------------------------------------------------------------------

    /**
     * Whether new module daemons are built for the chroot. A cheap, cached decision (no root calls): the feature and
     * root are on, root wasn't refused, and the last probe passed ([ready]) or did on the previous run ([hint]), which
     * lets a start go straight to chroot instead of starting under proot and restarting.
     */
    fun active(featureOn: Boolean, rootOn: Boolean, rootDenied: Boolean, ready: Boolean, hint: Boolean): Boolean =
        featureOn && rootOn && !rootDenied && (ready || hint)

    // ---- falling back -------------------------------------------------------------------------

    /**
     * Counts failed launches per daemon. A launch failed when the launcher reported a setup error, or the
     * command exited within [FAST_EXIT_MS] with an error (su refused, chroot missing a shell...). After
     * [FALLBACK_AFTER] in a row the daemon falls back to proot until the next probe or restart of the app.
     */
    class Fallback {
        private val failures = HashMap<String, Int>()
        private val reasons = LinkedHashMap<String, Reason>()

        @Synchronized fun isFallback(name: String) = name in reasons

        /** Daemons running under proot because the chroot failed, with the reason. */
        @Synchronized fun reasons(): Map<String, Reason> = LinkedHashMap(reasons)

        /** Records one exit; true when this one tipped [name] into the fallback list. */
        @Synchronized fun record(name: String, code: Int, ranMs: Long): Boolean {
            if (name in reasons) return false
            val failed = code == SETUP_FAILED || code == WORKDIR_FAILED || (code != 0 && ranMs < FAST_EXIT_MS)
            if (!failed) {
                if (ranMs >= FAST_EXIT_MS) failures.remove(name)
                return false
            }
            val n = (failures[name] ?: 0) + 1
            failures[name] = n
            if (n < FALLBACK_AFTER) return false
            reasons[name] = Reason(reasonCode(code), code)
            failures.remove(name)
            return true
        }

        @Synchronized fun clear() { failures.clear(); reasons.clear() }
    }

    /** Why a daemon fell back: a short [code] the dashboard translates, and the exit status that tipped it. */
    data class Reason(val code: String, val exit: Int)

    fun reasonCode(exit: Int): String = when (exit) {
        SETUP_FAILED -> "setup_failed"
        WORKDIR_FAILED -> "workdir"
        else -> "exited"
    }
}
