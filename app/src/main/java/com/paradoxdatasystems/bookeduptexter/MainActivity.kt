package com.paradoxdatasystems.bookeduptexter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.paradoxdatasystems.bookeduptexter.databinding.ActivityMainBinding
import com.paradoxdatasystems.bookeduptexter.databinding.ItemHistoryBinding
import com.paradoxdatasystems.bookeduptexter.databinding.ItemStepBinding
import com.paradoxdatasystems.bookeduptexter.databinding.ViewInfoBulletsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat

/**
 * The app's only screen, in three views:
 *
 *  - Guided setup: opened by bookeduptexter://pair?... from BookedUp ("Turn on texting for X"),
 *    or, when not connected and opened any other way, with 6-digit code entry. Lists only the
 *    steps still needed; when they're done the link connects by itself (the link is the
 *    confirmation; a link to a server other than BookedUp's needs one extra tap).
 *  - Done: "Texting is on. You can go back to BookedUp."
 *  - Status: opened by bookeduptexter://status, the notification, or App info when connected.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val store by lazy { Store.get(this) }
    private val ticker = Handler(Looper.getMainLooper())
    private var pairing = false

    // ---- guided-setup state (saved across rotation / process death, except the link itself,
    //      which is re-read from the launch intent so the key isn't copied into saved state)
    private var link: Protocol.Pairing? = null
    private var linkHandled = false       // link connected (or rejected); don't re-read it
    private var otherServerOk = false     // owner tapped "Connect to <host>"
    private var guiding = false
    private var showDone = false
    private var disconnectedHere = false
    private val shownSteps = HashSet<Int>()
    private val attempted = HashSet<Int>()
    private val skipped = HashSet<Int>()

    private val tick = object : Runnable {
        override fun run() {
            render()
            ticker.postDelayed(this, 30_000)
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Store.K_LOOK && store.look?.toJson() != shownLook) {
            recreate()   // the owner changed their look in BookedUp
            return@OnSharedPreferenceChangeListener
        }
        ticker.removeCallbacks(renderSoon)
        ticker.postDelayed(renderSoon, 100)
    }
    private var painter: LookPainter? = null
    private var shownLook: String? = null
    private val renderSoon = Runnable { render() }

    // ------------------------------------------------------------ permission launchers

    private val smsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startServiceIfReady(checkNow = true)
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.SEND_SMS)) {
            // "Don't ask again", or blocked as a restricted setting: send them to Settings.
            // Same steps as the "Heads up" card; kept short here.
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.sms_denied_title)
                .setMessage(if (restrictedSettings) R.string.sms_denied_msg_restricted else R.string.sms_denied_msg)
                .setPositiveButton(R.string.open_settings) { _, _ -> openAppSettings() }
                .setNegativeButton(R.string.cancel, null)
                .show().also(::paintDialog)
        }
        render()
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && Build.VERSION.SDK_INT >= 33 &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) openNotificationSettings()
            if (granted) startServiceIfReady(checkNow = false) // re-post the ongoing notification
            render()
        }

    private val batteryRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        render()
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        // The business's look from BookedUp (light or dark, colours, heading font); none = the app's own pink.
        val look = store.look
        shownLook = look?.toJson()
        if (look != null) {
            delegate.localNightMode =
                if (look.dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        painter = look?.let { LookPainter(this, it) }
        painter?.let {
            window.decorView.setBackgroundColor(it.bg)
            it.paint(b.root)
        }

        val pad = intArrayOf(b.scroll.paddingLeft, b.scroll.paddingTop, b.scroll.paddingRight, b.scroll.paddingBottom)
        ViewCompat.setOnApplyWindowInsetsListener(b.scroll) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.updatePadding(
                left = pad[0] + bars.left, top = pad[1] + bars.top,
                right = pad[2] + bars.right, bottom = pad[3] + bars.bottom,
            )
            insets
        }

        setUpGuide()
        setUpDone()
        setUpStatus()
        b.versionText.text = getString(R.string.version_footer, BuildConfig.VERSION_NAME)

        if (savedInstanceState != null) {
            restoreState(savedInstanceState)
            if (!linkHandled) readLink(intent, fresh = false)
        } else {
            route(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        route(intent)
        render()
    }

    override fun onResume() {
        super.onResume()
        store.prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        ticker.post(tick)
        startServiceIfReady(checkNow = false)
        lifecycleScope.launch(Dispatchers.IO) { Engine.maybeCheckForUpdate(store, force = true) }
    }

    override fun onPause() {
        store.prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        ticker.removeCallbacks(tick)
        ticker.removeCallbacks(renderSoon)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("linkHandled", linkHandled)
        outState.putBoolean("otherServerOk", otherServerOk)
        outState.putBoolean("guiding", guiding)
        outState.putBoolean("showDone", showDone)
        outState.putBoolean("disconnectedHere", disconnectedHere)
        outState.putIntArray("shown", shownSteps.toIntArray())
        outState.putIntArray("attempted", attempted.toIntArray())
        outState.putIntArray("skipped", skipped.toIntArray())
    }

    private fun restoreState(s: Bundle) {
        linkHandled = s.getBoolean("linkHandled")
        otherServerOk = s.getBoolean("otherServerOk")
        guiding = s.getBoolean("guiding")
        showDone = s.getBoolean("showDone")
        disconnectedHere = s.getBoolean("disconnectedHere")
        s.getIntArray("shown")?.let { shownSteps += it.toList() }
        s.getIntArray("attempted")?.let { attempted += it.toList() }
        s.getIntArray("skipped")?.let { skipped += it.toList() }
    }

    private fun startServiceIfReady(checkNow: Boolean) {
        if (store.isConnected && SmsSender.hasSmsPermission(this)) {
            KeepAliveWorker.schedule(this)
            TexterService.start(this, checkNow)
        }
    }

    // ------------------------------------------------------------ routing

    private fun route(intent: Intent?) {
        resetGuide()
        val data = intent?.data
        if (intent?.action == Intent.ACTION_VIEW && data?.scheme == SCHEME && data.host == "pair") {
            readLink(intent, fresh = true)
        } else if (!store.isConnected) {
            startGuide()
        }
        // bookeduptexter://status, the notification, App info: status if connected (see render()).
    }

    private fun resetGuide() {
        link = null; linkHandled = false; otherServerOk = false
        guiding = false; showDone = false; disconnectedHere = false
        shownSteps.clear(); attempted.clear(); skipped.clear()
    }

    private fun startGuide() {
        guiding = true
        showDone = false
        shownSteps.clear()
        for (step in 1..3) if (!stepDone(step)) shownSteps += step
    }

    /** bookeduptexter://pair?server=<base>&key=<secret>&business=<name> */
    private fun readLink(intent: Intent?, fresh: Boolean) {
        val data: Uri = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || data.scheme != SCHEME || data.host != "pair") return
        val p = try {
            Protocol.pairFromLink(
                data.getQueryParameter("server"), data.getQueryParameter("key"),
                data.getQueryParameter("business"), getString(R.string.your_business),
            )
        } catch (_: UnsupportedOperationException) {
            null
        }
        if (p == null) {
            linkHandled = true
            if (fresh) MaterialAlertDialogBuilder(this).setMessage(R.string.link_bad)
                .setPositiveButton(android.R.string.ok, null).show().also(::paintDialog)
            if (!store.isConnected) startGuide()
            return
        }
        link = p
        if (fresh) startGuide() else guiding = true
    }

    // ------------------------------------------------------------ guided setup

    private fun setUpGuide() {
        setUpStep(b.step1, R.string.step1_title, R.string.step1_desc) { askSms() }
        setUpStep(b.step2, R.string.step2_title, R.string.step2_desc) { askNotifications() }
        setUpStep(b.step3, R.string.step3_title, R.string.step3_desc) { askBatteryExemption() }
        b.step2.skip.setOnClickListener { skipped += 2; render() }
        b.step3.skip.setOnClickListener { skipped += 3; render() }
        b.otherServerButton.setOnClickListener { otherServerOk = true; render() }
        b.smsInfoSettings.setOnClickListener { openAppSettings() }
        if (!restrictedSettings) {
            // Android 12 and below: no "restricted settings" warning, so just what the app does.
            b.smsInfoTitle.setText(R.string.info_title)
            b.smsInfoIntro.isVisible = false
            b.smsInfoBullets.rowWhy.isVisible = false
            b.smsInfoBullets.rowPlay.isVisible = false
            b.smsInfoUnlock.isVisible = false
            b.smsInfoSettings.isVisible = false
        }

        b.connectButton.setOnClickListener { pairWithCode() }
        b.codeInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                pairWithCode(); true
            } else false
        }
    }

    private fun setUpStep(step: ItemStepBinding, title: Int, desc: Int, action: () -> Unit) {
        step.title.setText(title)
        step.desc.setText(desc)
        step.action.setOnClickListener { action() }
    }

    private fun stepDone(step: Int): Boolean = when (step) {
        1 -> SmsSender.hasSmsPermission(this)
        2 -> Notifications.canPost(this)
        3 -> batteryOk()
        else -> true
    }

    /** Texts must be allowed; notifications and battery can be skipped after one try. */
    private fun stepsSatisfied() = stepDone(1) && (stepDone(2) || 2 in skipped) && (stepDone(3) || 3 in skipped)

    private fun batteryOk(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    private fun askSms() {
        attempted += 1
        smsPermission.launch(Manifest.permission.SEND_SMS)
    }

    private fun askNotifications() {
        attempted += 2
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else openNotificationSettings()
    }

    @SuppressLint("BatteryLife") // sideloaded, not on Play; the owner is told why first
    private fun askBatteryExemption() {
        attempted += 3
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())
        try {
            batteryRequest.launch(direct)
        } catch (_: ActivityNotFoundException) {
            safeStart(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    /** Connects (link) / finishes the guide once everything needed is in place. */
    private fun maybeFinishGuide() {
        if (!guiding || showDone || !stepsSatisfied()) return
        val l = link
        if (l != null) {
            if (!Protocol.isDefaultServer(l.server) && !otherServerOk) return
            if (store.key == l.key && store.server == l.server) store.updateBusiness(l.business)
            else store.connect(l)
            Notifications.clearDisconnected(this)
            link = null
            linkHandled = true
        } else if (!store.isConnected) {
            return // waiting for the 6-digit code
        }
        guiding = false
        showDone = true
        startServiceIfReady(checkNow = true)
    }

    private fun pairWithCode() {
        if (pairing) return
        val code = Protocol.cleanPairCode(b.codeInput.text?.toString().orEmpty())
        if (code == null) {
            b.codeLayout.error = getString(R.string.code_invalid)
            return
        }
        b.codeLayout.error = null
        pairing = true
        b.connectButton.isEnabled = false
        b.connectButton.setText(R.string.connecting)
        hideKeyboard()
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                // Saved right here so a successful pairing isn't lost if the screen goes away mid-call.
                Api.pair(Protocol.DEFAULT_SERVER, code, Build.MODEL ?: "Android")
                    .also { if (it is Api.Result.Ok) store.connect(it.value) }
            }
            pairing = false
            b.connectButton.isEnabled = true
            b.connectButton.setText(R.string.connect)
            when (r) {
                is Api.Result.Ok -> {
                    b.codeInput.text = null
                    disconnectedHere = false
                    Notifications.clearDisconnected(this@MainActivity)
                    startServiceIfReady(checkNow = true)
                }
                is Api.Result.Http -> b.codeLayout.error = when (r.code) {
                    400, 404, 410 -> r.error ?: getString(R.string.pair_bad_code)
                    429 -> getString(R.string.pair_too_many)
                    else -> getString(R.string.pair_server_error)
                }
                Api.Result.Network -> b.codeLayout.error = getString(R.string.pair_network)
                Api.Result.Bad -> b.codeLayout.error = getString(R.string.pair_server_error)
            }
            render()
        }
    }

    private fun renderGuide() {
        val l = link
        val business = l?.business ?: store.business.takeIf { store.isConnected }
        b.guideTitle.text = if (business != null) getString(R.string.guide_title_business, business)
        else getString(R.string.guide_title)

        b.disconnectedCard.isVisible = l == null && !store.isConnected && (disconnectedHere || store.disconnectedByServer)
        b.disconnectedText.setText(if (disconnectedHere) R.string.disconnected_here else R.string.disconnected_by_server)

        val otherHost = l?.server?.takeIf { !Protocol.isDefaultServer(it) }?.let { Protocol.hostOf(it) }
        b.otherServerCard.isVisible = otherHost != null && !otherServerOk
        if (otherHost != null) {
            b.otherServerText.text = getString(R.string.other_server_msg, otherHost)
            b.otherServerButton.text = getString(R.string.other_server_button, otherHost)
        }

        b.smsInfoCard.isVisible = !stepDone(1)

        var n = 0
        for ((step, view) in listOf(1 to b.step1, 2 to b.step2, 3 to b.step3)) {
            val done = stepDone(step) || step in skipped
            view.root.isVisible = step in shownSteps || !done
            if (!view.root.isVisible) continue
            n++
            renderBadge(view.badge, n, stepDone(step))
            view.action.isVisible = !done
            view.skip.isVisible = !done && step != 1 && step in attempted
        }

        // Code entry only without a link (set up from the web dashboard).
        b.codeStep.isVisible = l == null
        if (l == null) {
            renderBadge(b.codeBadge, n + 1, store.isConnected)
            b.connectBox.isVisible = !store.isConnected
            if (store.isConnected) b.codeDesc.text = getString(R.string.step_code_connected, store.business)
            else b.codeDesc.setText(R.string.step_code_desc)
        }
    }

    private fun renderBadge(badge: TextView, number: Int, done: Boolean) {
        if (done) {
            badge.setText(R.string.check_mark)
            badge.setBackgroundResource(R.drawable.badge_done)
            badge.setTextColor(painter?.onAccentColor ?: themeColor(com.google.android.material.R.attr.colorOnPrimary))
            painter?.let { badge.backgroundTintList = ColorStateList.valueOf(it.accentColor) }
        } else {
            badge.text = NumberFormat.getIntegerInstance().format(number)
            badge.setBackgroundResource(R.drawable.badge_todo)
            badge.setTextColor(painter?.accentTextColor ?: themeColor(androidx.appcompat.R.attr.colorPrimary))
            painter?.let { badge.backgroundTintList = ColorStateList.valueOf(it.accentColor) }
        }
    }

    // ------------------------------------------------------------ done

    private fun setUpDone() {
        b.backButton.setOnClickListener { backToBookedUp() }
        b.seeStatusButton.setOnClickListener { showDone = false; render() }
    }

    /**
     * finish() returns to BookedUp when we were started inside its task. BookedUp's
     * Linking.openURL starts us in our own task, so then bring BookedUp's task to the front too.
     */
    private fun backToBookedUp() {
        if (isTaskRoot) {
            packageManager.getLaunchIntentForPackage(BOOKEDUP_PACKAGE)?.let { i ->
                try {
                    startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: ActivityNotFoundException) {
                }
            }
        }
        finish()
    }

    // ------------------------------------------------------------ status

    private fun setUpStatus() {
        b.checkNowButton.setOnClickListener {
            if (store.paused) {
                Toast.makeText(this, R.string.status_paused, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.checking_toast, Toast.LENGTH_SHORT).show()
                TexterService.start(this, checkNow = true)
            }
        }
        b.pauseSwitch.setOnCheckedChangeListener { _, checked -> onPauseChanged(checked) }
        b.simRow.setOnClickListener { showSimPicker() }
        b.infoButton.setOnClickListener { showInfo() }
        b.disconnectButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.disconnect_title)
                .setMessage(R.string.disconnect_msg)
                .setPositiveButton(R.string.disconnect_confirm) { _, _ ->
                    Engine.disconnectFromPhone(this)
                    resetGuide()
                    disconnectedHere = true
                    startGuide()
                    render()
                }
                .setNegativeButton(R.string.cancel, null)
                .show().also(::paintDialog)
        }
        b.updateCard.setOnClickListener {
            store.availableUpdate()?.let { (_, url) -> safeStart(Intent(Intent.ACTION_VIEW, url.toUri())) }
        }
    }

    private fun onPauseChanged(paused: Boolean) {
        if (store.paused == paused) return
        store.paused = paused
        if (!paused) TexterService.start(this, checkNow = true)
        render()
    }

    /** "What this app can and can't do" (status screen). */
    private fun showInfo() {
        val v = ViewInfoBulletsBinding.inflate(layoutInflater)
        v.rowWhy.isVisible = false
        val pad = (20 * resources.displayMetrics.density).toInt()
        v.root.setPadding(pad, pad / 2, pad, 0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.info_title)
            .setView(v.root)
            .setPositiveButton(android.R.string.ok, null)
            .show().also(::paintDialog)
    }

    private fun showSimPicker() {
        val sims = Sims.active(this)
        if (sims.isEmpty()) return
        val labels = ArrayList<String>()
        val ids = ArrayList<Int>()
        labels += getString(R.string.sim_default); ids += -1
        for (s in sims) {
            labels += s.label; ids += s.subId
        }
        val checked = ids.indexOf(store.simSubId).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sim_pick_title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                store.simSubId = ids[which]
                d.dismiss()
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show().also(::paintDialog)
    }

    private fun renderStatus() {
        val now = System.currentTimeMillis()
        b.businessName.text = store.business

        val (text, ok) = when {
            store.paused -> getString(R.string.status_paused) to false
            store.status == Store.Status.UNREACHABLE -> getString(R.string.status_unreachable) to false
            store.status == Store.Status.RATE_LIMITED -> getString(R.string.status_rate_limited) to false
            store.lastOkAt == 0L -> getString(R.string.status_checking) to true
            else -> getString(R.string.status_ok, relative(store.lastOkAt, now)) to true
        }
        b.statusText.text = text
        b.statusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, if (ok) R.color.status_ok else R.color.status_warn))
        val note = store.note
        b.noteText.isVisible = !store.paused && !note.isNullOrEmpty()
        b.noteText.text = note

        val update = store.availableUpdate()
        b.updateCard.isVisible = update != null
        if (update != null) b.updateText.text = getString(R.string.update_msg, update.first)

        val fix: Pair<Int, () -> Unit>? = when {
            !stepDone(1) -> R.string.attention_sms to { askSms() }
            !stepDone(2) -> R.string.attention_notifications to { askNotifications() }
            !stepDone(3) -> R.string.attention_battery to { askBatteryExemption() }
            else -> null
        }
        b.attentionCard.isVisible = fix != null
        if (fix != null) {
            b.attentionText.setText(fix.first)
            b.attentionButton.setOnClickListener { fix.second() }
        }

        val history = store.history()
        b.sentToday.text = NumberFormat.getIntegerInstance().format(history.sentToday(Store.dayKey(now)))

        if (b.pauseSwitch.isChecked != store.paused) b.pauseSwitch.isChecked = store.paused

        val sims = if (Sims.slotCount(this) >= 2) Sims.active(this) else emptyList()
        b.simRow.isVisible = sims.size >= 2
        if (b.simRow.isVisible) {
            val sub = store.simSubId
            b.simValue.text = if (sub == -1) getString(R.string.sim_default)
            else sims.firstOrNull { it.subId == sub }?.label ?: getString(R.string.sim_chosen)
        }

        renderHistory(history.entries)
    }

    private fun renderHistory(entries: List<History.Entry>) {
        b.historyEmpty.isVisible = entries.isEmpty()
        val list = b.historyList
        list.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val okColor = ContextCompat.getColor(this, R.color.status_ok)
        val errColor = themeColor(androidx.appcompat.R.attr.colorError)
        for (e in entries) {
            val row = ItemHistoryBinding.inflate(inflater, list, false)
            row.mark.text = if (e.ok) "✓" else "!"
            row.mark.setTextColor(if (e.ok) okColor else errColor)
            row.phone.text = if (e.last4.isEmpty()) getString(R.string.phone_unknown)
            else getString(R.string.phone_ending, e.last4)
            row.time.text = formatTime(e.at)
            row.preview.text = e.preview
            row.preview.isVisible = e.preview.isNotEmpty()
            row.error.isVisible = !e.ok
            row.error.text = e.error
            painter?.paint(row.root)
            row.mark.setTextColor(if (e.ok) okColor else errColor)
            list.addView(row.root)
        }
    }

    // ------------------------------------------------------------ render

    private fun render() {
        if (!::b.isInitialized) return
        if (showDone && !store.isConnected) showDone = false
        if (!showDone && !guiding && !store.isConnected) startGuide()
        maybeFinishGuide()

        b.doneSection.isVisible = showDone
        b.guideSection.isVisible = !showDone && guiding
        b.statusSection.isVisible = !showDone && !guiding
        when {
            showDone -> b.doneBusiness.text = store.business
            guiding -> renderGuide()
            else -> renderStatus()
        }
    }

    // ------------------------------------------------------------ helpers

    private fun relative(time: Long, now: Long): String =
        if (now - time < 60_000) getString(R.string.just_now)
        else DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS).toString()

    private fun formatTime(at: Long): String {
        var flags = DateUtils.FORMAT_SHOW_TIME
        if (!DateUtils.isToday(at)) flags = flags or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
        return DateUtils.formatDateTime(this, at, flags)
    }

    /** Dialogs get the business's look too. */
    private fun paintDialog(d: androidx.appcompat.app.AlertDialog) {
        val p = painter ?: return
        d.window?.decorView?.let { p.paint(it) }
    }

    private fun themeColor(attr: Int): Int {
        val ta = obtainStyledAttributes(intArrayOf(attr))
        try {
            return ta.getColor(0, 0)
        } finally {
            ta.recycle()
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(b.codeInput.windowToken, 0)
        b.codeInput.clearFocus()
    }

    private fun openAppSettings() =
        safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun openNotificationSettings() {
        val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        safeStart(i)
    }

    private fun safeStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.cant_open, Toast.LENGTH_SHORT).show()
        }
    }

    /** Android 13+ blocks SMS for sideloaded apps until "Allow restricted settings" is turned on. */
    private val restrictedSettings = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    companion object {
        const val SCHEME = "bookeduptexter"
        const val STATUS_URI = "bookeduptexter://status"
        const val BOOKEDUP_PACKAGE = "com.paradoxdatasystems.bookedup"
    }
}
