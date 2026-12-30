package dev.homedroid

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import java.io.File
import java.util.Locale

/** Phone settings, grouped by topic; edits happen in bottom sheets and apply when saved. */
class SettingsActivity : MobileActivity() {
    private lateinit var cfg: Config
    private val p get() = design.p
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var keepOn: MobileUi.SwitchRow
    private lateinit var burnIn: MobileUi.SwitchRow
    private lateinit var standbyAfter: MobileUi.ListRow
    private lateinit var autostart: MobileUi.SwitchRow
    private lateinit var memoryLogs: MobileUi.SwitchRow
    private lateinit var lock: MobileUi.SwitchRow
    private lateinit var changePin: MobileUi.ListRow
    private var biometric: MobileUi.SwitchRow? = null
    private lateinit var lockAfter: MobileUi.ListRow
    private lateinit var background: MobileUi.ListRow
    private lateinit var backgroundPill: MobileUi.Pill
    private lateinit var root: MobileUi.SwitchRow
    private lateinit var rootManage: MobileUi.ListRow

    /** Seconds before the app lock asks for the PIN again, in the order the sheet shows them. */
    private val lockTimes = listOf(0, 60, 300, 900)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = Config(this)
        val page = design.page(SettingsActivity::class.java, getString(R.string.nav_settings))

        // The dashboard follows the browser locale.
        val language = design.group(page, getString(R.string.settings_language))
        language.item(design.listRow(Icon.Globe, getString(R.string.settings_language),
            value = languageName(cfg.language)) {
            val values = LocaleCore.offered
            val follows = if (LocaleCore.pinned(cfg.language)) null else
                getString(R.string.settings_language_follows, languageName(LocaleCore.effective(cfg.language, Locale.getDefault())))
            val subtitle = listOfNotNull(follows, getString(R.string.settings_language_note)).joinToString("\n\n")
            design.choose(getString(R.string.settings_language), values.map { languageName(it) to null },
                values.indexOf(cfg.language), subtitle) { i ->
                cfg.language = values[i]
                ui.postDelayed({ recreate() }, 180)
            }
        }.view)

        // Display
        val look = design.group(page, getString(R.string.settings_display))
        look.item(design.column().apply {
            setPadding(design.dp(Space.MD), design.dp(Space.SM), design.dp(Space.MD), design.dp(Space.SM))
            val head = design.row()
            head.addView(design.iconBadge(Icon.Contrast, sizeDp = 32), design.lp(design.dp(32), design.dp(32), end = Space.MD))
            val words = design.column()
            words.addView(design.text(getString(R.string.settings_theme), TypeStyle.BodyLarge))
            head.addView(words, design.lp(0, -2, 1f))
            addView(head)
            val values = listOf("system", "light", "dark", "oled")
            addView(design.segmented(listOf(getString(R.string.settings_theme_auto), getString(R.string.settings_theme_light),
                getString(R.string.settings_theme_dark), getString(R.string.settings_theme_oled)), values.indexOf(cfg.appearance).coerceAtLeast(0)) { i ->
                cfg.appearance = values[i]; ui.postDelayed({ recreate() }, 180)
            }.view, design.lp(top = Space.SM))
        })
        if (Palette.dynamicAvailable()) look.item(design.switchRow(Icon.Swatch, getString(R.string.settings_wallpaper), null, cfg.dynamicColor) {
            cfg.dynamicColor = it; ui.postDelayed({ recreate() }, 250)
        }.view)
        keepOn = design.switchRow(Icon.Phone, getString(R.string.settings_keep_on), null,
            cfg.keepScreenOn) { cfg.keepScreenOn = it }
        look.item(keepOn.view)
        burnIn = design.switchRow(Icon.Shield, getString(R.string.settings_burn_in), "", cfg.burnInProtection) { cfg.burnInProtection = it; bind() }
        look.item(burnIn.view)
        standbyAfter = design.listRow(Icon.Clock, getString(R.string.settings_standby), null) {
            design.choose(getString(R.string.settings_standby), BurnIn.MINUTES.map { getString(R.string.settings_minutes_short, it) to null },
                BurnIn.MINUTES.indexOf(cfg.standbyMinutes)) { i -> cfg.standbyMinutes = BurnIn.MINUTES[i]; bind() }
        }
        look.item(standbyAfter.view)

        // Server
        val server = design.group(page, getString(R.string.settings_server))
        autostart = design.switchRow(Icon.Power, getString(R.string.settings_start_on_boot), null, cfg.autostart) { cfg.autostart = it }
        server.item(autostart.view)
        memoryLogs = design.switchRow(Icon.Logs, getString(R.string.settings_memory_logs), null, cfg.memoryOnlyLogs) {
            ServerService.applyLogStorage(this, it)
        }
        server.item(memoryLogs.view)

        // App lock
        val security = design.group(page, getString(R.string.settings_app_lock))
        lock = design.switchRow(Icon.Lock, getString(R.string.settings_pin_lock), null, AppLock.enabled(this)) { on -> if (on) setPin(change = false) else removePin() }
        security.item(lock.view)
        changePin = design.listRow(Icon.Key, getString(R.string.settings_change_pin), null) { setPin(change = true) }
        security.item(changePin.view)
        if (AppLock.biometricAvailable(this)) {
            biometric = design.switchRow(Icon.Fingerprint, getString(R.string.settings_biometric), null, AppLock.biometricEnabled(this)) {
                AppLock.setBiometricEnabled(this, it)
            }.also { security.item(it.view) }
        }
        lockAfter = design.listRow(Icon.Clock, getString(R.string.settings_lock_after), null) {
            val current = lockTimes.indexOf(AppLock.timeoutSeconds(this))
            design.choose(getString(R.string.settings_lock_after), lockTimes.map { lockLabel(it) to null }, current) { i ->
                AppLock.setTimeoutSeconds(this, lockTimes[i]); bind()
            }
        }
        security.item(lockAfter.view)

        // Access & security
        val access = design.group(page, getString(R.string.settings_access))
        access.item(design.listRow(Icon.Key, getString(R.string.settings_dashboard_password), null) { editPassword() }.view)
        access.item(design.listRow(Icon.Terminal, getString(R.string.settings_terminal), null, Trailing.External) {
            DashboardActivity.open(this, "terminal")
        }.view)

        // Phone & permissions
        val phone = design.group(page, getString(R.string.settings_phone))
        background = design.listRow(Icon.Bolt, getString(R.string.settings_background), "") {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName)) systemSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            else design.disclose(DisclosureCore.Kind.BATTERY) {
                systemSettings(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }
        backgroundPill = design.pill()
        background.end.addView(backgroundPill.view, 0, design.lp(-2, -2, start = Space.SM))
        phone.item(background.view)
        phone.item(design.listRow(Icon.Bell, getString(R.string.settings_permissions), null, Trailing.External) {
            systemSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }.view)
        phone.item(design.listRow(Icon.Folder, getString(R.string.settings_storage), null, Trailing.External) {
            if (Storage.hasAccess(this)) Storage.requestAccess(this) else design.disclose(DisclosureCore.Kind.STORAGE) { Storage.requestAccess(this) }
        }.view)
        if (Build.VERSION.SDK_INT >= 31) phone.item(design.listRow(Icon.Info, getString(R.string.settings_phantom), null) {
            val s = design.sheet(getString(R.string.settings_phantom), getString(R.string.settings_phantom_sheet_body))
            s.body.addView(design.text(getString(R.string.phantom_tip), TypeStyle.BodyMedium, p.onSurfaceVariant).apply {
                setTextIsSelectable(true); background = design.shape(p.surfaceHighest, Shape.MD)
                setPadding(design.dp(Space.MD), design.dp(Space.MD), design.dp(Space.MD), design.dp(Space.MD))
            }, design.lp(top = Space.SM))
            s.done(); s.show()
        }.view)

        // Root (opt-in; su is never run until this is on)
        val rootGroup = design.group(page, getString(R.string.settings_root))
        root = design.switchRow(Icon.Shield, getString(R.string.settings_root_switch), "", cfg.rootEnabled) { setRoot(it) }
        rootGroup.item(root.view)
        rootManage = design.listRow(Icon.Tune, getString(R.string.settings_root_manage), null, Trailing.External) {
            DashboardActivity.open(this, "root")
        }
        rootGroup.item(rootManage.view)

        bind()
        if (savedInstanceState == null) design.enter(page)
    }

    override fun onResumeUnlocked() {
        bind()
        // Granting or revoking "All files access" changes every daemon's volume binds: reconcile
        // so they take effect now instead of at some unrelated change.
        val access = Storage.hasAccess(this)
        if (access != lastStorageAccess) {
            lastStorageAccess = access
            if (ServerService.running) ServerService.reconcile(this)
        }
    }

    private var lastStorageAccess = Storage.hasAccess(this)

    /** Shows the current values; settings can also change from the web dashboard. */
    private fun bind() {
        keepOn.set(cfg.keepScreenOn, animate = false)
        burnIn.set(cfg.burnInProtection, animate = false)
        standbyAfter.setVisible(cfg.burnInProtection)
        standbyAfter.setValue(getString(R.string.settings_minutes_short, cfg.standbyMinutes))
        autostart.set(cfg.autostart, animate = false)
        memoryLogs.set(cfg.memoryOnlyLogs, animate = false)

        val locked = AppLock.enabled(this)
        lock.set(locked, animate = false)
        changePin.setVisible(locked)
        lockAfter.setVisible(locked)
        lockAfter.setValue(lockValue(AppLock.timeoutSeconds(this)))
        biometric?.let { it.row.setVisible(locked); it.set(AppLock.biometricEnabled(this), animate = false) }

        root.set(cfg.rootEnabled, animate = false)
        rootManage.setVisible(cfg.rootEnabled)

        val allowed = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        backgroundPill.set(if (allowed) getString(R.string.settings_allowed) else getString(R.string.settings_action_needed), if (allowed) Tone.Success else Tone.Warning)
    }

    private fun rootStatus(state: RootCore.State): String = getString(when (state) {
        RootCore.State.UNAVAILABLE -> R.string.settings_root_unavailable
        RootCore.State.OFF -> R.string.settings_root_off
        RootCore.State.PENDING -> R.string.settings_root_pending
        RootCore.State.GRANTED -> R.string.settings_root_granted
        RootCore.State.DENIED -> R.string.settings_root_denied
    })

    /** Turning root on asks the root manager in the background; off undoes every root feature, so it runs off the UI thread too. */
    private fun setRoot(on: Boolean) {
        Thread({
            Root.get(this).setEnabled(on)
            ui.post { if (!isDestroyed) bind() }
        }, "root-switch").apply { isDaemon = true }.start()
        root.row.setSupporting(getString(if (on) R.string.settings_root_pending else R.string.settings_root_off))
        // The grant arrives once the user answers the root manager.
        for (delay in listOf(3_000L, 8_000L, 20_000L, 35_000L)) ui.postDelayed({ if (!isDestroyed) bind() }, delay)
    }

    /** A language preference as the label shown in Settings. */
    private fun languageName(pref: String): String = when (LocaleCore.normalize(pref)) {
        LocaleCore.ENGLISH -> getString(R.string.settings_language_english)
        LocaleCore.PORTUGUESE_BRAZIL -> getString(R.string.settings_language_portuguese)
        LocaleCore.ARABIC -> getString(R.string.settings_language_arabic)
        LocaleCore.TRADITIONAL_CHINESE -> getString(R.string.settings_language_chinese)
        LocaleCore.SPANISH -> getString(R.string.settings_language_spanish)
        LocaleCore.RUSSIAN -> getString(R.string.settings_language_russian)
        else -> getString(R.string.settings_language_system)
    }

    /** "Immediately" or "After 5 minutes", for the lock-after sheet. */
    private fun lockLabel(seconds: Int): String {
        if (seconds == 0) return getString(R.string.settings_lock_immediately)
        val minutes = seconds / 60
        return resources.getQuantityString(R.plurals.settings_lock_after_minutes, minutes, minutes)
    }

    /** The compact value shown on the lock-after row. */
    private fun lockValue(seconds: Int): String = when {
        seconds == 0 -> getString(R.string.settings_lock_immediately)
        seconds % 60 == 0 -> getString(R.string.settings_lock_minutes_value, seconds / 60)
        else -> getString(R.string.settings_lock_seconds_value, seconds)
    }

    private fun systemSettings(intent: Intent) {
        try { startActivity(intent) } catch (_: android.content.ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun saved(message: String = getString(R.string.common_saved)) = design.snackbar(if (ServerService.active) getString(R.string.common_saved_restarting, message) else message)

    /** A bottom sheet with fields; [save] returns true when the input was valid and applied. */
    private fun editor(title: String, subtitle: String?, action: String = getString(R.string.common_save), build: (MobileUi.Sheet) -> (() -> Boolean)) {
        val s = design.sheet(title, subtitle)
        val save = build(s)
        s.actions(action) { save() }
        s.show()
    }

    private fun portFree(port: Int) = try { java.net.ServerSocket(port).close(); true } catch (_: java.io.IOException) { false }

    // --- app lock ---------------------------------------------------------------------------

    private fun setPin(change: Boolean) {
        val s = design.sheet(if (change) getString(R.string.settings_change_pin) else getString(R.string.settings_set_pin), getString(R.string.settings_pin_sheet_body))
        val current = if (change) design.field(s.body, getString(R.string.settings_current_pin), "", secret = true, numeric = true) else null
        val pin = design.field(s.body, getString(R.string.settings_new_pin), "", secret = true, numeric = true)
        val again = design.field(s.body, getString(R.string.settings_confirm_pin), "", secret = true, numeric = true)
        var done = false
        s.actions(if (change) getString(R.string.settings_change_pin) else getString(R.string.settings_turn_on)) {
            listOfNotNull(current, pin, again).forEach { it.error(null) }
            val wait = AppLock.waitMs(this)
            when {
                current != null && wait > 0 -> { current.error(getString(R.string.settings_pin_wait, (wait + 999) / 1000)); false }
                current != null && !AppLock.tryPin(this, current.value) -> { current.error(getString(R.string.settings_wrong_pin)); current.edit.setText(""); false }
                !AppLockCore.validPin(pin.value) -> { pin.error(getString(R.string.settings_pin_format)); false }
                pin.value != again.value -> { again.error(getString(R.string.settings_pin_mismatch)); again.edit.setText(""); false }
                else -> {
                    AppLock.setPin(this, pin.value)
                    done = true
                    design.snackbar(if (change) getString(R.string.settings_pin_changed) else getString(R.string.settings_app_lock_on))
                    true
                }
            }
        }
        s.onClosed = { bind(); if (!done && !change) lock.set(false) }
        s.show()
    }

    private fun removePin() {
        val s = design.sheet(getString(R.string.settings_lock_off_title), getString(R.string.settings_lock_off_body))
        val pin = design.field(s.body, getString(R.string.settings_pin), "", secret = true, numeric = true)
        s.actions(getString(R.string.settings_turn_off), ButtonKind.Danger) {
            pin.error(null)
            val wait = AppLock.waitMs(this)
            when {
                wait > 0 -> { pin.error(getString(R.string.settings_pin_wait, (wait + 999) / 1000)); false }
                !AppLock.tryPin(this, pin.value) -> { pin.error(getString(R.string.settings_wrong_pin)); pin.edit.setText(""); false }
                else -> { AppLock.clearPin(this); design.snackbar(getString(R.string.settings_app_lock_off)); true }
            }
        }
        s.onClosed = { bind() }
        s.show()
    }

    // --- access -----------------------------------------------------------------------------

    private fun editPassword() = editor(getString(R.string.settings_dashboard_password), getString(R.string.settings_password_sheet_body)) { s ->
        val password = design.field(s.body, getString(R.string.settings_new_password), "", secret = true, supporting = getString(R.string.settings_password_support))
        val confirm = design.field(s.body, getString(R.string.settings_confirm_password), "", secret = true)
        val save: () -> Boolean = {
            listOf(password, confirm).forEach { it.error(null) }
            val value = password.value
            when {
                !PhoneSettings.validPassword(value) -> { password.error(getString(R.string.settings_password_error)); false }
                value != confirm.value -> { confirm.error(getString(R.string.settings_password_mismatch)); false }
                else -> { Dashboard.changePasswordFromPhone(this, value); design.snackbar(getString(R.string.settings_password_changed)); true }
            }
        }
        save
    }

    private companion object {
    }

    override fun onDestroy() { ui.removeCallbacksAndMessages(null); super.onDestroy() }

}
