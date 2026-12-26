package dev.homedroid

import android.app.Activity
import java.io.File

/**
 * Choosing where an app keeps its bulk data (its library). Shared by the Apps page and the
 * Service Manager's service sheet: a volume picked before storage access was granted is applied
 * once the grant comes back, so call [applyPendingIfAllowed] on resume and on permission result.
 */
object StoragePicker {
    private var pending: Pair<AppDef, File>? = null

    fun choose(activity: Activity, design: MobileUi, apps: Apps, cfg: Config, app: AppDef) {
        val volumes = Storage.volumes(activity)
        val current = cfg.storageDir(app)
        val label = if (app.id == "audiobookshelf") activity.getString(R.string.module_audiobookshelf_library) else app.storageLabel
        val options = listOf<Pair<String, String?>>("Inside the app" to "Default · no permission needed") +
            volumes.map { it.label to "${formatSize(it.free)} free" + if (it.appDirOnly) " · deleted if Homedroid is uninstalled" else "" }
        val selected = if (current == null) 0 else volumes.indexOfFirst { Storage.folderOn(it, app).path == current }.let { if (it < 0) -1 else it + 1 }
        design.choose("${label} location", options, selected, "Where ${app.name} keeps its ${label?.lowercase()}. Existing files are not moved.") { i ->
            if (i == 0) { setStorage(activity, design, apps, cfg, app, null); return@choose }
            val volume = volumes[i - 1]
            val dir = Storage.folderOn(volume, app)
            if (!Storage.needsAccess(volume) || Storage.hasAccess(activity)) {
                setStorage(activity, design, apps, cfg, app, dir)
            } else {
                pending = app to dir
                design.snackbar("Allow file access so ${app.name} can use $dir", long = true)
                design.disclose(DisclosureCore.Kind.STORAGE) { Storage.requestAccess(activity) }
            }
        }
    }

    fun applyPendingIfAllowed(activity: Activity, design: MobileUi, apps: Apps, cfg: Config) {
        val (app, dir) = pending ?: return
        if (!Storage.hasAccess(activity)) return
        pending = null
        setStorage(activity, design, apps, cfg, app, dir)
    }

    private fun formatSize(bytes: Long) =
        if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1L shl 30).toDouble()) else "${bytes shr 20} MB"

    private fun setStorage(activity: Activity, design: MobileUi, apps: Apps, cfg: Config, app: AppDef, dir: File?) {
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) {
            design.snackbar("Couldn't create $dir", long = true)
            return
        }
        cfg.setStorageDir(app, dir?.path)
        if (ServerService.running) ServerService.reconcile(activity)
        val sharing = apps.catalog.filter { it.storageKey == app.storageKey && it != app }.joinToString { it.name }
        design.snackbar("${app.name}${if (sharing.isEmpty()) "" else " and $sharing"} now use ${dir ?: "app storage"}. Existing files were not moved.", long = true)
    }
}
