package com.digitalvault.core.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.digitalvault.R
import com.digitalvault.core.accessibility.matcher.ChromeIncognitoMatcher
import com.digitalvault.core.accessibility.matcher.InstagramReelsMatcher
import com.digitalvault.core.accessibility.matcher.InstagramShareMatcher
import com.digitalvault.core.accessibility.matcher.SurfaceMatcher
import com.digitalvault.core.accessibility.matcher.SurfaceMatchers
import com.digitalvault.core.accessibility.matcher.TikTokFeedMatcher
import com.digitalvault.core.accessibility.matcher.YouTubeRvxShortsMatcher
import com.digitalvault.core.accessibility.matcher.YouTubeShortsMatcher
import com.digitalvault.MainActivity
import com.digitalvault.core.accessibility.matcher.anyVisibleDescendantDescriptionMatches
import com.digitalvault.core.accessibility.matcher.findVisibleNodesByText
import com.digitalvault.core.accessibility.matcher.hasDescendantWithExactText
import com.digitalvault.core.accessibility.matcher.hasVisibleNodeWithExactText
import com.digitalvault.core.accessibility.matcher.hasVisibleNodeWithTextOrHintMatching
import com.digitalvault.core.accessibility.matcher.hasVisibleNodeWithTextOrHintPrefix
import com.digitalvault.core.accessibility.matcher.hasVisibleNodeWithViewId
import com.digitalvault.core.data.AppUsageRepository
import com.digitalvault.core.data.BreakUsageRepository
import com.digitalvault.core.data.DnsRepository
import com.digitalvault.core.data.LimitBlockedDomains
import com.digitalvault.core.data.RulesRepository
import com.digitalvault.core.data.VaultRepository
import com.digitalvault.core.data.model.AppRule
import com.digitalvault.core.data.model.BlockMode
import com.digitalvault.core.data.vaultDataStore
import com.digitalvault.core.permissions.SetupPermissions
import com.digitalvault.core.service.VaultNotifications
import com.digitalvault.core.vpn.VaultVpnService
import com.digitalvault.ui.lock.BlockOverlayController
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val DISMISS_MINUTES = 5
private const val HOLD_MILLIS = 1600
private const val ICON_SIZE_PX = 144
private const val SETTINGS_UNLOCK_SECONDS = 60L
private const val VPN_GUARD_TICK_MILLIS = 2_000L
private const val VPN_GUARD_DELAY_MILLIS = 10_000L
private const val VPN_ACTIVATION_HOME_WINDOW_MILLIS = 60_000L
private const val VPN_CONSENT_DIALOG_PACKAGE = "com.android.vpndialogs"
private const val SELF_TRIGGERED_HOME_GUARD_MILLIS = 1_000L
private const val SELF_TRIGGERED_HOME_BROADCAST_WINDOW_MILLIS = 5_000L
private const val INSTAGRAM_SETTLE_GUARD_MILLIS = 350L
private const val VPN_ACTIVATION_BACK_ATTEMPTS = 3
private const val VPN_ACTIVATION_BACK_DELAY_MILLIS = 400L
private const val FAST_TRIGGER_SETTLE_MILLIS = 400L
private const val HOME_TAB_TAP_GUARD_MILLIS = 1_500L
private const val HOME_FEED_RETURN_SETTLE_MILLIS = 1_500L
private const val HOME_TAB_LABEL = "Home"
private const val SETTLE_RETRY_BUFFER_MILLIS = 50L
private val FAST_TRIGGER_SURFACE_IDS = setOf("instagram_share")
private const val HOME_SCROLL_TRIGGER_SCREEN_HEIGHT_FRACTION = 0.5f
private const val HOME_SCROLL_REPEAT_TRIGGER_SCREEN_HEIGHT_FRACTION = 0.1
private const val TIKTOK_PACKAGE_NAME = "com.zhiliaoapp.musically"
private const val GRID_TILE_DESCRIPTION_MARKER = " at row "
private const val GRID_TILE_DESCRIPTION_EXACT = "Image of Post"
private const val IG_DM_COMPOSER_VIEW_ID = "com.instagram.android:id/row_thread_composer_edittext"

private fun isInstagramDmReplyBarVisible(root: ScreenNode): Boolean =
    !InstagramZoneGuard.isFriendsReelsFeed(root) &&
        (
            root.hasVisibleNodeWithTextOrHintPrefix("Reply to") ||
                root.hasVisibleNodeWithTextOrHintPrefix("Reply in group to") ||
                root.hasVisibleNodeWithViewId(IG_DM_COMPOSER_VIEW_ID) ||
                root.hasVisibleNodeWithTextOrHintMatching { it.startsWith("Message") && !it.startsWith("Messages") }
            )
private const val USAGE_TICK_MILLIS = 10_000L
private const val USAGE_ACTIVE_TICK_MILLIS = 2_000L
private const val USAGE_MIN_TICK_MILLIS = 250L
private const val MILLIS_PER_DAY = 24 * 60 * 60_000L
private const val USAGE_MAX_TICK_MILLIS = 20_000L
private const val USAGE_PERSIST_INTERVAL_MILLIS = 60_000L
private const val USAGE_FINAL_SAVE_TIMEOUT_MILLIS = 1_000L
private val AUDIO_STOP_PACKAGES = setOf(YouTubeShortsMatcher.packageName, YouTubeRvxShortsMatcher.packageName)

class VaultAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var overlayController: BlockOverlayController? = null
    private var vaultRepository: VaultRepository? = null
    private var breakUsageRepository: BreakUsageRepository? = null
    private var appUsageRepository: AppUsageRepository? = null
    private var powerManager: PowerManager? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var breakLastUsedAtMillisByPackage: Map<String, Long> = emptyMap()

    @Volatile
    private var fullBlockRules: Map<String, AppRule> = emptyMap()

    @Volatile
    private var surfaceRules: Map<String, AppRule> = emptyMap()

    @Volatile
    private var timeRules: Map<String, AppRule> = emptyMap()

    @Volatile
    private var usageTrackedPackages: Set<String> = emptySet()

    private var lastSyncedLimitDomains: Map<String, String>? = null

    private val usageMillisByPackage = mutableMapOf<String, Long>()
    private var usageDate: LocalDate = LocalDate.now()
    private var usageTickerJob: Job? = null
    private var lastUsageTickAtMillis: Long = 0L
    private var lastUsagePersistAtMillis: Long = 0L
    private var usageForegroundPackage: String? = null

    @Volatile
    private var isPasswordSet: Boolean = false

    @Volatile
    private var settingsUnlockedUntilMillis: Long = 0L

    @Volatile
    private var blockedDomains: Set<String> = emptySet()

    private val allowedUntil = mutableMapOf<String, Long>()
    private val surfaceEntries = mutableMapOf<String, SurfaceEntry>()
    private var activeBlockedPackage: String? = null
    private var systemDialogsReceiver: BroadcastReceiver? = null
    private var screenStateReceiver: BroadcastReceiver? = null

    @Volatile
    private var isInstagramSettingsOrProfile: Boolean = false

    @Volatile
    private var allowedInstagramReelIdentity: String? = null

    @Volatile
    private var isTikTokBackNavigated: Boolean = false

    @Volatile
    private var isTikTokDmVideoOpen: Boolean = false

    @Volatile
    private var instagramBackReelLockedIdentity: String? = null

    @Volatile
    private var instagramBackReelSingleOriginIdentity: String? = null

    @Volatile
    private var isInstagramBackReelExempt: Boolean = false

    @Volatile
    private var wasLastInstagramScreenNonExemptOrigin: Boolean = true

    @Volatile
    private var wasLastInstagramScreenSingleReelOrigin: Boolean = false

    @Volatile
    private var isInstagramOnGridStreak: Boolean = false

    @Volatile
    private var isInstagramInSavedSection: Boolean = false

    @Volatile
    private var isInstagramBackReelExemptFromSingleReelOrigin: Boolean = false

    @Volatile
    private var isInstagramReelContext: Boolean = false

    @Volatile
    private var isInstagramHomeFeed: Boolean = true

    @Volatile
    private var isInstagramStoryViewersSheetOpen: Boolean = false

    @Volatile
    private var instagramHomeScrollPositionPx: Int = 0

    @Volatile
    private var isInstagramHomeScrollAboveThreshold: Boolean = false

    @Volatile
    private var instagramHomeScrollLastTriggerPositionPx: Int = 0

    @Volatile
    private var instagramHomeTabTappedAtMillis: Long = 0L

    @Volatile
    private var instagramHomeFeedEnteredAtMillis: Long = 0L

    @Volatile
    private var instagramDmReelLockedIdentity: String? = null

    @Volatile
    private var isInstagramDmReelExempt: Boolean = false

    @Volatile
    private var selfTriggeredHomeAtMillis: Long = 0L

    @Volatile
    private var isVpnBlockingEnabled: Boolean = false

    @Volatile
    private var isVpnTunnelUp: Boolean = false

    private var vpnDownSinceMillis: Long = 0L
    private var goHomeAfterVpnUntilMillis: Long = 0L

    @Volatile
    private var isAwaitingSelfTriggeredHomeBroadcast: Boolean = false

    private var isDispatchingEvent: Boolean = false
    private var hasCapturedEventScreen: Boolean = false
    private var capturedEventScreen: ScreenNode? = null

    private class SurfaceEntry {
        var isInTarget: Boolean = false
        var enteredTargetAtMillis: Long = 0L
        var settleRetryJob: Job? = null
    }

    private val selfTriggeredHomeGuardRetryJobs = mutableMapOf<String, Job>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlayController = BlockOverlayController(this)
        audioManager = ContextCompat.getSystemService(this, AudioManager::class.java)
        val repository = VaultRepository(vaultDataStore)
        vaultRepository = repository
        val breakUsage = BreakUsageRepository(vaultDataStore)
        breakUsageRepository = breakUsage
        powerManager = ContextCompat.getSystemService(this, PowerManager::class.java)
        val appUsage = AppUsageRepository(vaultDataStore)
        appUsageRepository = appUsage

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val sinceSelfTriggeredHome = System.currentTimeMillis() - selfTriggeredHomeAtMillis
                if (sinceSelfTriggeredHome < SELF_TRIGGERED_HOME_GUARD_MILLIS) {
                    isAwaitingSelfTriggeredHomeBroadcast = false

                    return
                }
                if (isAwaitingSelfTriggeredHomeBroadcast) {
                    isAwaitingSelfTriggeredHomeBroadcast = false
                    if (sinceSelfTriggeredHome < SELF_TRIGGERED_HOME_BROADCAST_WINDOW_MILLIS) {
                        return
                    }
                }
                if (overlayController?.isShowing == true && overlayController?.kind != BlockOverlayController.OverlayKind.VPN_REQUIRED) {
                    activeBlockedPackage = null
                    overlayController?.hide()
                    abandonAudioFocus()
                }
            }
        }
        systemDialogsReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> onScreenOff()
                    Intent.ACTION_SCREEN_ON -> onScreenOn()
                }
            }
        }
        screenStateReceiver = screenReceiver
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        serviceScope.launch {
            RulesRepository(vaultDataStore).rules.collectLatest { rules ->
                fullBlockRules = rules
                    .filter { it.mode == BlockMode.FULL_BLOCK }
                    .associateBy { it.packageName }
                surfaceRules = rules
                    .filter { it.mode == BlockMode.SURFACE_BLOCK }
                    .associateBy { it.packageName }
                timeRules = rules
                    .filter { it.hasTimeRestrictions }
                    .associateBy { it.packageName }
                usageTrackedPackages = rules.map { it.packageName }.toSet()
                recomputeMonitoredPackages()
                updateUsageTicker()
                syncLimitBlockedDomains()
            }
        }
        serviceScope.launch {
            repository.config.collectLatest { config ->
                isPasswordSet = config.isPasswordSet
                settingsUnlockedUntilMillis = config.unlockedForSettingsUntil?.toEpochMilli() ?: 0L
                if (System.currentTimeMillis() < settingsUnlockedUntilMillis &&
                    overlayController?.kind != BlockOverlayController.OverlayKind.VPN_REQUIRED
                ) {
                    activeBlockedPackage = null
                    overlayController?.hide()
                }
                recomputeMonitoredPackages()
            }
        }
        serviceScope.launch {
            DnsRepository(vaultDataStore).config.collectLatest { config ->
                blockedDomains = config.blockedDomains + config.limitBlockedDomains.keys
                isVpnBlockingEnabled = config.isVpnBlockingEnabled
                isVpnTunnelUp = config.isVpnRunning
                recomputeMonitoredPackages()
            }
        }
        serviceScope.launch {
            while (isActive) {
                delay(VPN_GUARD_TICK_MILLIS)
                evaluateVpnGuard()
            }
        }
        serviceScope.launch {
            val saved = appUsage.secondsFor(usageDate)
            saved.forEach { (savedPackage, seconds) ->
                usageMillisByPackage[savedPackage] = maxOf(usageMillisByPackage[savedPackage] ?: 0L, seconds * 1_000L)
            }
        }
        serviceScope.launch {
            breakUsage.lastUsedAtMillisByPackage.collectLatest { usage ->
                breakLastUsedAtMillisByPackage = usage
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) {
            return
        }
        isDispatchingEvent = true
        try {
            handleAccessibilityEvent(event)
        } finally {
            isDispatchingEvent = false
            hasCapturedEventScreen = false
            capturedEventScreen = null
        }
    }

    private fun handleAccessibilityEvent(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        if (packageName == this.packageName) {
            return
        }
        onUsagePackageSeen(packageName)
        if (System.currentTimeMillis() < settingsUnlockedUntilMillis) {
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            -> {
                if (packageName == InstagramZoneGuard.PACKAGE_NAME) {
                    matchedRoot(packageName)?.let { updateInstagramSavedSection(it) }
                    matchedRoot(packageName)?.let { updateInstagramZone(it) }
                    matchedRoot(packageName)?.let { updateInstagramBackReelZone(it) }
                    matchedRoot(packageName)?.let { updateInstagramDmReelExemption(it) }
                    matchedRoot(packageName)?.let { updateInstagramReelContext(it) }
                    matchedRoot(packageName)?.let { updateInstagramHomeFeedContext(it) }
                }
                if (packageName == TIKTOK_PACKAGE_NAME) {
                    matchedRoot(packageName)?.let { updateTikTokZone(it) }
                }
                if (packageName in SettingsGuard.watchedPackages) {
                    guardSettingsScreen()
                } else {
                    val isBrowserWatched = packageName in BrowserGuard.watchedPackages
                    if (isBrowserWatched) {
                        guardBrowser(packageName)
                    }
                    val timeRule = timeRules[packageName]
                    if (timeRule != null && enforceTimeRule(packageName, timeRule)) {
                        return
                    }
                    val rule = surfaceRules[packageName]
                    when {
                        rule != null -> evaluateSurface(packageName, rule)
                        fullBlockRules.containsKey(packageName) ->
                            blockFullApp(packageName, fullBlockRules.getValue(packageName))
                        !isBrowserWatched && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                            activeBlockedPackage = null
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val timeRule = timeRules[packageName]
                if (timeRule != null && enforceTimeRule(packageName, timeRule)) {
                    return
                }
                if (packageName == InstagramZoneGuard.PACKAGE_NAME) {
                    matchedRoot(packageName)?.let { updateInstagramSavedSection(it) }
                    matchedRoot(packageName)?.let { updateInstagramBackReelZone(it) }
                    matchedRoot(packageName)?.let { updateInstagramDmReelExemption(it) }
                    matchedRoot(packageName)?.let { updateInstagramReelContext(it) }
                    matchedRoot(packageName)?.let { updateInstagramHomeFeedContext(it) }
                    handleInstagramHomeFeedScroll(event)
                }
                val rule = surfaceRules[packageName] ?: return
                evaluateSurface(packageName, rule)
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (packageName == InstagramZoneGuard.PACKAGE_NAME) {
                    handleInstagramHomeTabTap(event)
                }
            }
        }
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        super.onDestroy()
        saveUsageBeforeShutdown()
        systemDialogsReceiver?.let { runCatching { unregisterReceiver(it) } }
        systemDialogsReceiver = null
        screenStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenStateReceiver = null
        overlayController?.hide()
        overlayController = null
        abandonAudioFocus()
        serviceScope.cancel()
    }

    private fun blockFullApp(packageName: String, rule: AppRule) {
        if (isTemporarilyAllowed(packageName)) {
            return
        }
        if (overlayController?.isShowing == true) {
            return
        }
        if (activeBlockedPackage == packageName) {
            return
        }
        if (isWithinSelfTriggeredHomeGuard()) {
            return
        }
        if (isSuppressedInstagramZone(packageName)) {
            return
        }
        if (isSuppressedInstagramBackReelZone(packageName)) {
            return
        }
        if (isSuppressedInstagramDmReelZone(packageName)) {
            return
        }
        activeBlockedPackage = packageName
        val usedToday = hasUsedBreakToday(packageName)
        showTimeoutWall(
            loadAppLabel(packageName),
            loadAppIcon(packageName),
            allowBreak = rule.allowBreak && !usedToday,
            breakUsedToday = rule.allowBreak && usedToday,
        ) {
            dismissForBreak(packageName)
        }
        goHome(packageName)
    }

    private fun updateUsageTicker() {
        if (usageTrackedPackages.isEmpty()) {
            usageTickerJob?.cancel()
            usageTickerJob = null

            return
        }
        if (usageTickerJob?.isActive == true) {
            return
        }
        lastUsageTickAtMillis = SystemClock.elapsedRealtime()
        usageTickerJob = serviceScope.launch {
            while (isActive) {
                delay(nextUsageTickDelayMillis())
                onUsageTick()
            }
        }
    }

    private fun restartUsageTicker() {
        usageTickerJob?.cancel()
        usageTickerJob = null
        updateUsageTicker()
    }

    private fun onUsagePackageSeen(packageName: String) {
        if (packageName == usageForegroundPackage || packageName !in usageTrackedPackages) {
            return
        }
        if (powerManager?.isInteractive != true || overlayController?.isShowing == true) {
            return
        }
        if (matchedRoot(packageName) == null) {
            return
        }
        creditUsage()
        usageForegroundPackage = packageName
        restartUsageTicker()
        if (packageName == InstagramZoneGuard.PACKAGE_NAME) {
            instagramHomeFeedEnteredAtMillis = SystemClock.elapsedRealtime()
        }
    }

    private fun onScreenOff() {
        val hadTrackedPackage = usageForegroundPackage != null
        creditUsage()
        usageForegroundPackage = null
        if (hadTrackedPackage) {
            persistUsage()
        }
    }

    private fun onScreenOn() {
        if (usageTrackedPackages.isNotEmpty()) {
            restartUsageTicker()
        }
    }

    private fun creditUsage(hasLeftDuringInterval: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val elapsedMillis = (now - lastUsageTickAtMillis).coerceIn(0L, USAGE_MAX_TICK_MILLIS)
        lastUsageTickAtMillis = now
        val packageName = usageForegroundPackage ?: return
        val creditedMillis = if (hasLeftDuringInterval) elapsedMillis / 2 else elapsedMillis
        usageMillisByPackage[packageName] = (usageMillisByPackage[packageName] ?: 0L) + creditedMillis
    }

    private fun nextUsageTickDelayMillis(): Long {
        val packageName = usageForegroundPackage ?: return USAGE_TICK_MILLIS
        val rule = timeRules[packageName] ?: return USAGE_ACTIVE_TICK_MILLIS
        var delayMillis = USAGE_ACTIVE_TICK_MILLIS
        if (rule.isDailyLimitEnabled) {
            val remainingMillis = rule.dailyLimitMinutes * 60_000L - (usageMillisByPackage[packageName] ?: 0L)
            if (remainingMillis > 0) {
                delayMillis = minOf(delayMillis, remainingMillis)
            }
        }
        if (rule.isScheduleEnabled) {
            delayMillis = minOf(delayMillis, millisUntilMinuteOfDay(rule.scheduleStartMinute))
        }
        allowedUntil[packageName]?.let { until ->
            val remainingBreakMillis = until - System.currentTimeMillis()
            if (remainingBreakMillis > 0) {
                delayMillis = minOf(delayMillis, remainingBreakMillis)
            }
        }

        return delayMillis.coerceAtLeast(USAGE_MIN_TICK_MILLIS)
    }

    private fun millisUntilMinuteOfDay(minuteOfDay: Int): Long {
        val nowMillisOfDay = LocalTime.now().toNanoOfDay() / 1_000_000L
        val difference = Math.floorMod(minuteOfDay * 60_000L - nowMillisOfDay, MILLIS_PER_DAY)

        return if (difference == 0L) MILLIS_PER_DAY else difference
    }

    private fun onUsageTick() {
        val previousPackage = usageForegroundPackage
        val isScreenUsable = powerManager?.isInteractive == true && overlayController?.isShowing != true
        val foregroundPackage = if (isScreenUsable) rootInActiveWindow?.packageName?.toString() else null
        val trackedPackage = foregroundPackage?.takeIf { it in usageTrackedPackages }
        val hasLeftTrackedPackage = previousPackage != null && previousPackage != trackedPackage
        creditUsage(hasLeftDuringInterval = hasLeftTrackedPackage)
        usageForegroundPackage = trackedPackage
        rollUsageDateIfNeeded()
        val rule = foregroundPackage?.let { timeRules[it] }
        val isPersistDue = SystemClock.elapsedRealtime() - lastUsagePersistAtMillis >= USAGE_PERSIST_INTERVAL_MILLIS
        val isLimitJustReached = rule != null && isDailyLimitReached(rule) && !isTemporarilyAllowed(rule.packageName)
        if (hasLeftTrackedPackage || isPersistDue || isLimitJustReached) {
            persistUsage()
        }
        if (rule != null) {
            enforceTimeRule(rule.packageName, rule)
        }
        syncLimitBlockedDomains()
    }

    private fun syncLimitBlockedDomains() {
        val desired = timeRules.values
            .filter { timeRestrictionReason(it) != null && !isTemporarilyAllowed(it.packageName) }
            .flatMap { LimitBlockedDomains.BY_PACKAGE[it.packageName].orEmpty() }
            .associate { it.domain to it.label }
        if (desired == lastSyncedLimitDomains) {
            return
        }
        lastSyncedLimitDomains = desired
        serviceScope.launch {
            DnsRepository(vaultDataStore).setLimitBlockedDomains(desired)
        }
    }

    private fun rollUsageDateIfNeeded() {
        val today = LocalDate.now()
        if (today == usageDate) {
            return
        }
        usageDate = today
        usageMillisByPackage.clear()
        persistUsage()
    }

    private fun usageSecondsSnapshot(): Map<String, Long> =
        usageMillisByPackage.mapValues { (_, millis) -> millis / 1_000L }

    private fun persistUsage() {
        lastUsagePersistAtMillis = SystemClock.elapsedRealtime()
        val repository = appUsageRepository ?: return
        val date = usageDate
        val snapshot = usageSecondsSnapshot()
        serviceScope.launch {
            repository.save(date, snapshot)
        }
    }

    private fun saveUsageBeforeShutdown() {
        creditUsage()
        val repository = appUsageRepository ?: return
        val date = usageDate
        val snapshot = usageSecondsSnapshot()
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(USAGE_FINAL_SAVE_TIMEOUT_MILLIS) {
                repository.save(date, snapshot)
            }
        }
    }

    private fun isDailyLimitReached(rule: AppRule): Boolean =
        rule.isDailyLimitEnabled &&
            (usageMillisByPackage[rule.packageName] ?: 0L) >= rule.dailyLimitMinutes * 60_000L

    private fun timeRestrictionReason(rule: AppRule): String? {
        val now = LocalTime.now()
        if (rule.isScheduleActiveAt(now.hour * 60 + now.minute)) {
            return "Locked until ${formatClock(rule.scheduleEndMinute)}."
        }
        if (isDailyLimitReached(rule)) {
            return "Daily limit of ${formatDuration(rule.dailyLimitMinutes)} reached."
        }

        return null
    }

    private fun formatClock(minuteOfDay: Int): String = "%02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)

    private fun formatDuration(minutes: Int): String = "%d:%02d".format(minutes / 60, minutes % 60)

    private fun enforceTimeRule(packageName: String, rule: AppRule): Boolean {
        val reason = timeRestrictionReason(rule) ?: return false
        if (isTemporarilyAllowed(packageName)) {
            return false
        }
        if (overlayController?.isShowing == true) {
            return true
        }
        if (activeBlockedPackage == packageName) {
            return true
        }
        if (isWithinSelfTriggeredHomeGuard()) {
            return true
        }
        activeBlockedPackage = packageName
        val usedToday = hasUsedBreakToday(packageName)
        showTimeoutWall(
            loadAppLabel(packageName),
            loadAppIcon(packageName),
            allowBreak = rule.allowBreak && !usedToday,
            breakUsedToday = rule.allowBreak && usedToday,
            lockReason = reason,
        ) {
            dismissForBreak(packageName)
        }
        goHome(packageName)

        return true
    }

    private fun guardBrowser(packageName: String) {
        if (VaultVpnService.isRunning.value) {
            return
        }
        if (overlayController?.isShowing == true) {
            return
        }
        if (isWithinSelfTriggeredHomeGuard()) {
            return
        }
        val root = activeScreen() ?: return

        if (blockedDomains.isEmpty()) {
            return
        }
        val domain = BrowserGuard.findBlockedDomain(root, blockedDomains, packageName)
        if (domain == null) {
            if (activeBlockedPackage == packageName) {
                activeBlockedPackage = null
            }

            return
        }
        if (activeBlockedPackage == packageName) {
            return
        }
        activeBlockedPackage = packageName
        showTimeoutWall(
            domain,
            loadAppIcon(packageName),
            allowBreak = false,
            breakUsedToday = false,
            isDomainBlock = true,
        ) {}
        goHome(packageName)
    }

    private fun updateInstagramZone(root: ScreenNode) {
        if (InstagramZoneGuard.isOwnProfileShowing(root)) {
            isInstagramSettingsOrProfile = true
            allowedInstagramReelIdentity = null

            return
        }
        if (InstagramZoneGuard.isMainReelsTab(root) || isInstagramGridScreen(root)) {
            isInstagramSettingsOrProfile = false
            allowedInstagramReelIdentity = null

            return
        }
        if (InstagramZoneGuard.isSettingsOrOwnProfile(root)) {
            isInstagramSettingsOrProfile = true
            allowedInstagramReelIdentity = null

            return
        }
        if (!isInstagramSettingsOrProfile) {
            return
        }
        val reelIdentity = InstagramZoneGuard.findReelIdentity(root) ?: return
        val lockedIdentity = allowedInstagramReelIdentity
        if (lockedIdentity == null) {
            allowedInstagramReelIdentity = reelIdentity
        } else if (lockedIdentity != reelIdentity) {
            isInstagramSettingsOrProfile = false
            allowedInstagramReelIdentity = null
        }
    }

    private fun isSuppressedInstagramZone(packageName: String): Boolean =
        packageName == InstagramZoneGuard.PACKAGE_NAME && isInstagramSettingsOrProfile

    private fun updateTikTokZone(root: ScreenNode) {
        val isOnMainTabBar = root.findVisibleNodesByText("For You").isNotEmpty() &&
            root.findVisibleNodesByText("Following").isNotEmpty()
        if (isOnMainTabBar) {
            isTikTokBackNavigated = false
            isTikTokDmVideoOpen = false

            return
        }
        if (TikTokFeedMatcher.isDmComposerVisible(root)) {
            isTikTokDmVideoOpen = true

            return
        }
        if (isTikTokDmVideoOpen) {
            return
        }
        if (TikTokFeedMatcher.isWatchingFeedVideo(root)) {
            isTikTokBackNavigated = false

            return
        }
        if (root.hasDescendantWithExactText("Back")) {
            isTikTokBackNavigated = true
        }
    }

    private fun isSuppressedTikTokZone(packageName: String): Boolean =
        packageName == TIKTOK_PACKAGE_NAME && (isTikTokBackNavigated || isTikTokDmVideoOpen)

    private fun updateInstagramBackReelZone(root: ScreenNode) {
        val isExploreGrid = isInstagramExploreGridScreen(root)
        val isLikedGrid = isInstagramLikedGridScreen(root)
        val isSavedGrid = isInstagramSavedGridScreen(root)
        val isHomeFeed = InstagramZoneGuard.isHomeFeed(root) || isInstagramMainTabBarShowing(root)
        if (InstagramZoneGuard.isMainReelsTab(root) || isExploreGrid || isLikedGrid || isSavedGrid || isHomeFeed) {
            instagramBackReelLockedIdentity = null
            isInstagramBackReelExempt = false
            isInstagramBackReelExemptFromSingleReelOrigin = false
            instagramBackReelSingleOriginIdentity = null
            if (!isInstagramOnGridStreak || isLikedGrid || isSavedGrid || isHomeFeed) {
                wasLastInstagramScreenNonExemptOrigin = InstagramZoneGuard.isMainReelsTab(root) || (isExploreGrid && !isLikedGrid && !isSavedGrid)
                wasLastInstagramScreenSingleReelOrigin = isLikedGrid || isSavedGrid || isHomeFeed
            }
            isInstagramOnGridStreak = true

            return
        }
        isInstagramOnGridStreak = false
        val identity = InstagramZoneGuard.findReelIdentity(root)
        if (identity == null) {
            return
        }
        val lockedIdentity = instagramBackReelLockedIdentity
        if (lockedIdentity == null) {
            instagramBackReelLockedIdentity = identity
            isInstagramBackReelExempt = !wasLastInstagramScreenNonExemptOrigin
            isInstagramBackReelExemptFromSingleReelOrigin = isInstagramBackReelExempt && wasLastInstagramScreenSingleReelOrigin
            instagramBackReelSingleOriginIdentity = if (isInstagramBackReelExemptFromSingleReelOrigin) identity else null
            wasLastInstagramScreenNonExemptOrigin = false
            wasLastInstagramScreenSingleReelOrigin = false
        } else if (lockedIdentity != identity) {
            instagramBackReelLockedIdentity = identity
            if (identity == instagramBackReelSingleOriginIdentity) {
                isInstagramBackReelExempt = true
                isInstagramBackReelExemptFromSingleReelOrigin = true
            } else if (isInstagramBackReelExemptFromSingleReelOrigin) {
                isInstagramBackReelExempt = false
                isInstagramBackReelExemptFromSingleReelOrigin = false
            } else if (root.hasVisibleNodeWithExactText("Suggested")) {
                isInstagramBackReelExempt = false
            }
        }
    }

    private fun isInstagramExploreGridScreen(root: ScreenNode): Boolean =
        countDescendantsWithDescription(root, exact = null, marker = GRID_TILE_DESCRIPTION_MARKER) >= 2

    private fun isInstagramLikedGridScreen(root: ScreenNode): Boolean =
        countDescendantsWithDescription(root, exact = GRID_TILE_DESCRIPTION_EXACT, marker = null) >= 2

    private fun isInstagramSavedOverviewScreen(root: ScreenNode): Boolean =
        root.hasVisibleNodeWithExactText("Saved") && root.hasVisibleNodeWithExactText("Add to collection")

    private fun isInstagramSavedCollectionScreen(root: ScreenNode): Boolean =
        isInstagramInSavedSection &&
            root.hasVisibleNodeWithExactText("Back") &&
            !isInstagramMainTabBarShowing(root)

    private fun updateInstagramSavedSection(root: ScreenNode) {
        if (isInstagramSavedOverviewScreen(root)) {
            isInstagramInSavedSection = true
        } else if (isInstagramMainTabBarShowing(root)) {
            isInstagramInSavedSection = false
        }
    }

    private fun isInstagramSavedGridScreen(root: ScreenNode): Boolean =
        countDescendantsWithDescription(root, exact = null, marker = GRID_TILE_DESCRIPTION_MARKER) >= 2 &&
            (isInstagramSavedOverviewScreen(root) || isInstagramSavedCollectionScreen(root))

    private fun isInstagramGridScreen(root: ScreenNode): Boolean =
        isInstagramExploreGridScreen(root) || isInstagramLikedGridScreen(root) || isInstagramSavedGridScreen(root)

    private fun countDescendantsWithDescription(node: ScreenNode, exact: String?, marker: String?): Int {
        val description = node.contentDescription?.toString()
        val matches = node.isVisibleToUser &&
            description != null &&
            ((exact != null && description == exact) || (marker != null && description.contains(marker)))
        var count = if (matches) 1 else 0
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            count += countDescendantsWithDescription(child, exact, marker)
            if (count >= 2) {
                return count
            }
        }

        return count
    }

    private fun isSuppressedInstagramBackReelZone(packageName: String): Boolean =
        packageName == InstagramZoneGuard.PACKAGE_NAME && isInstagramBackReelExempt

    private fun isSuppressedInstagramDmReelZone(packageName: String): Boolean =
        packageName == InstagramZoneGuard.PACKAGE_NAME && isInstagramDmReelExempt

    private fun updateInstagramReelContext(root: ScreenNode) {
        if (isInstagramReelsMatcherActive(root)) {
            isInstagramReelContext = true

            return
        }
        if (isKnownNonReelInstagramScreen(root)) {
            isInstagramReelContext = false
        }
    }

    private fun updateInstagramDmReelExemption(root: ScreenNode) {
        if (isKnownNonDmReelInstagramScreen(root)) {
            instagramDmReelLockedIdentity = null
            isInstagramDmReelExempt = false

            return
        }

        val identity = InstagramZoneGuard.findReelIdentity(root)
        if (identity == null) {
            return
        }
        val replyBarVisible = isInstagramDmReplyBarVisible(root)
        if (replyBarVisible) {
            instagramDmReelLockedIdentity = identity
            isInstagramDmReelExempt = true

            return
        }
        if (isInstagramDmReelExempt && identity != instagramDmReelLockedIdentity) {
            isInstagramDmReelExempt = false
        }
        if (!isInstagramDmReelExempt) {
            instagramDmReelLockedIdentity = identity
        }
    }

    private fun isInstagramReelsMatcherActive(root: ScreenNode): Boolean {
        if (isInstagramDmReelExempt ||
            isInstagramDmReplyBarVisible(root) ||
            InstagramReelsMatcher.isDmMediaViewer(root)
        ) {
            return false
        }

        return InstagramReelsMatcher.isTargetSurface(root) ||
            (isInstagramReelContext &&
                (InstagramReelsMatcher.isCommentsDrawer(root) ||
                    InstagramReelsMatcher.isNoteQuickReplyDrawer(root) ||
                    InstagramReelsMatcher.isReplyContextMenu(root) ||
                    InstagramReelsMatcher.isPlaybackControlsDrawer(root)))
    }

    private fun isKnownNonReelInstagramScreen(root: ScreenNode): Boolean =
        isKnownNonDmReelInstagramScreen(root) ||
            isInstagramDmReplyBarVisible(root) ||
            InstagramReelsMatcher.isDmMediaViewer(root)

    private fun isKnownNonDmReelInstagramScreen(root: ScreenNode): Boolean =
        InstagramZoneGuard.isMainReelsTab(root) ||
            InstagramZoneGuard.isHomeFeed(root) ||
            InstagramZoneGuard.isSettingsOrOwnProfile(root) ||
            isInstagramGridScreen(root) ||
            isInstagramMainTabBarShowing(root)

    private fun isInstagramMainTabBarShowing(root: ScreenNode): Boolean =
        root.hasVisibleNodeWithExactText("Home") && root.hasVisibleNodeWithExactText("Profile")

    private fun isInstagramStoryViewersSheet(root: ScreenNode): Boolean =
        root.hasVisibleNodeWithExactText("Who viewed your story") ||
            root.hasVisibleNodeWithExactText("Story replies") ||
            root.anyVisibleDescendantDescriptionMatches { it.toString().endsWith("liked your story") }

    private fun updateInstagramHomeFeedContext(root: ScreenNode) {
        if (InstagramShareMatcher.isTargetSurface(root)) {
            return
        }
        if (isInstagramStoryViewersSheet(root)) {
            isInstagramStoryViewersSheetOpen = true

            return
        }
        val isHomeFeedTop = InstagramZoneGuard.isHomeFeed(root)
        if (isHomeFeedTop || (InstagramZoneGuard.isHomeFeedShowing(root) && !isInstagramGridScreen(root))) {
            if (!isInstagramHomeFeed) {
                instagramHomeFeedEnteredAtMillis = SystemClock.elapsedRealtime()
            }
            isInstagramHomeFeed = true
            isInstagramStoryViewersSheetOpen = false
            if (isHomeFeedTop && !isWithinInstagramHomeFeedReturnSettle()) {
                instagramHomeScrollPositionPx = 0
                isInstagramHomeScrollAboveThreshold = false
                instagramHomeScrollLastTriggerPositionPx = 0
            }

            return
        }
        val hasMainTabBar = isInstagramMainTabBarShowing(root)
        val isImmersiveReelViewer = !hasMainTabBar && InstagramZoneGuard.findReelIdentity(root) != null
        val isKnownOtherScreen = hasMainTabBar ||
            InstagramZoneGuard.isMainReelsTab(root) ||
            InstagramZoneGuard.isSettingsOrOwnProfile(root) ||
            isInstagramGridScreen(root) ||
            isImmersiveReelViewer ||
            isInstagramDmReplyBarVisible(root)
        if (isKnownOtherScreen) {
            isInstagramStoryViewersSheetOpen = false
            isInstagramHomeFeed = false
        }
    }

    private fun handleInstagramHomeFeedScroll(event: AccessibilityEvent) {
        if (!isInstagramHomeFeed || isInstagramStoryViewersSheetOpen || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return
        }
        if (isWithinInstagramHomeTabTapGuard() && !isWithinInstagramHomeFeedReturnSettle()) {
            return
        }
        instagramHomeScrollPositionPx = (instagramHomeScrollPositionPx + event.scrollDeltaY).coerceAtLeast(0)

        val thresholdFraction = surfaceRules[InstagramZoneGuard.PACKAGE_NAME]?.instagramHomeScrollThresholdScreens
            ?: HOME_SCROLL_TRIGGER_SCREEN_HEIGHT_FRACTION
        val bigThresholdPx = (resources.displayMetrics.heightPixels * thresholdFraction).toInt()
        if (instagramHomeScrollPositionPx < bigThresholdPx) {
            isInstagramHomeScrollAboveThreshold = false

            return
        }

        val repeatStepPx = (resources.displayMetrics.heightPixels * HOME_SCROLL_REPEAT_TRIGGER_SCREEN_HEIGHT_FRACTION).toInt()
        val shouldTrigger = !isInstagramHomeScrollAboveThreshold ||
            kotlin.math.abs(instagramHomeScrollPositionPx - instagramHomeScrollLastTriggerPositionPx) >= repeatStepPx
        if (!shouldTrigger) {
            return
        }

        isInstagramHomeScrollAboveThreshold = true
        instagramHomeScrollLastTriggerPositionPx = instagramHomeScrollPositionPx
        triggerInstagramHomeFeedScrollBlock()
    }

    private fun isWithinInstagramHomeFeedReturnSettle(): Boolean =
        SystemClock.elapsedRealtime() - instagramHomeFeedEnteredAtMillis < HOME_FEED_RETURN_SETTLE_MILLIS

    private fun isWithinInstagramHomeTabTapGuard(): Boolean =
        SystemClock.elapsedRealtime() - instagramHomeTabTappedAtMillis < HOME_TAB_TAP_GUARD_MILLIS

    private fun handleInstagramHomeTabTap(event: AccessibilityEvent) {
        if (event.contentDescription?.toString() != HOME_TAB_LABEL) {
            return
        }
        instagramHomeTabTappedAtMillis = SystemClock.elapsedRealtime()
    }

    private fun triggerInstagramHomeFeedScrollBlock() {
        val packageName = InstagramZoneGuard.PACKAGE_NAME
        val rule = surfaceRules[packageName] ?: fullBlockRules[packageName] ?: return
        if (isTemporarilyAllowed(packageName)) {
            return
        }
        if (overlayController?.isShowing == true) {
            return
        }
        if (activeBlockedPackage == packageName) {
            return
        }
        if (isWithinSelfTriggeredHomeGuard()) {
            return
        }
        activeBlockedPackage = packageName
        val usedToday = hasUsedBreakToday(packageName)
        showTimeoutWall(
            loadAppLabel(packageName),
            loadAppIcon(packageName),
            allowBreak = rule.allowBreak && !usedToday,
            breakUsedToday = rule.allowBreak && usedToday,
        ) {
            dismissForBreak(packageName)
        }
        goHome(packageName)
    }

    private fun activeScreen(): ScreenNode? {
        if (isDispatchingEvent && hasCapturedEventScreen) {
            return capturedEventScreen
        }
        val screen = rootInActiveWindow?.let(ScreenNode::capture)
        if (isDispatchingEvent) {
            capturedEventScreen = screen
            hasCapturedEventScreen = true
        }

        return screen
    }

    private fun matchedRoot(packageName: String): ScreenNode? {
        val root = activeScreen() ?: return null

        return if (root.packageName?.toString() == packageName) root else null
    }

    private fun isSurfaceMatcherActive(matcher: SurfaceMatcher, root: ScreenNode): Boolean {
        if (matcher.id in FAST_TRIGGER_SURFACE_IDS && !isInstagramReelContext) {
            return false
        }
        if (matcher.id == ChromeIncognitoMatcher.id && isChromeIncognitoShowing()) {
            return true
        }
        if (matcher.id == InstagramReelsMatcher.id) {
            return isInstagramReelsMatcherActive(root)
        }

        return matcher.isTargetSurface(root)
    }

    private fun isChromeIncognitoShowing(): Boolean =
        IncognitoNotificationListener.isChromeIncognitoActive ||
            windows.any { BrowserGuard.isIncognitoWindowTitle(it.title) }

    private fun matchersFor(packageName: String, rule: AppRule): List<SurfaceMatcher> =
        SurfaceMatchers.forPackage(packageName).filter { matcher ->
            rule.targetSurfaces.isEmpty() || matcher.id in rule.targetSurfaces
        }

    private fun evaluateSurface(packageName: String, rule: AppRule) {
        if (isTemporarilyAllowed(packageName)) {
            resetSurface(packageName)

            return
        }
        if (isWithinSelfTriggeredHomeGuard()) {
            resetSurface(packageName)
            scheduleSelfTriggeredHomeGuardRetry(packageName, rule)

            return
        }
        if (isSuppressedInstagramZone(packageName)) {
            resetSurface(packageName)

            return
        }
        if (isSuppressedTikTokZone(packageName)) {
            resetSurface(packageName)

            return
        }
        if (isSuppressedInstagramBackReelZone(packageName)) {
            resetSurface(packageName)

            return
        }
        if (isSuppressedInstagramDmReelZone(packageName)) {
            resetSurface(packageName)

            return
        }
        val root = matchedRoot(packageName) ?: return
        val matchers = matchersFor(packageName, rule)
        if (matchers.isEmpty()) {
            return
        }
        val matchedMatchers = matchers.filter { isSurfaceMatcherActive(it, root) }
        val isInTarget = matchedMatchers.isNotEmpty()
        val entry = surfaceEntries.getOrPut(packageName) { SurfaceEntry() }

        if (isInTarget) {
            if (!entry.isInTarget) {
                entry.isInTarget = true
                entry.enteredTargetAtMillis = SystemClock.elapsedRealtime()
            }
            val graceMillis = rule.graceSeconds * 1_000L
            val settleMillis = if (matchedMatchers.any { it.id in FAST_TRIGGER_SURFACE_IDS }) {
                FAST_TRIGGER_SETTLE_MILLIS
            } else if (packageName == InstagramZoneGuard.PACKAGE_NAME) {
                maxOf(graceMillis, INSTAGRAM_SETTLE_GUARD_MILLIS)
            } else {
                graceMillis
            }
            val elapsed = SystemClock.elapsedRealtime() - entry.enteredTargetAtMillis
            if (elapsed >= settleMillis) {
                blockSurface(packageName, rule)
            } else {
                entry.settleRetryJob?.cancel()
                entry.settleRetryJob = serviceScope.launch {
                    delay(settleMillis - elapsed + SETTLE_RETRY_BUFFER_MILLIS)
                    evaluateSurface(packageName, rule)
                }
            }
        } else if (entry.isInTarget) {
            resetSurface(packageName)
        }
    }

    private fun blockSurface(packageName: String, rule: AppRule) {
        resetSurface(packageName)
        if (overlayController?.isShowing == true) {
            return
        }
        if (isWithinSelfTriggeredHomeGuard()) {
            return
        }
        if (isSuppressedInstagramZone(packageName)) {
            return
        }
        if (isSuppressedTikTokZone(packageName)) {
            return
        }
        if (isSuppressedInstagramBackReelZone(packageName)) {
            return
        }
        if (isSuppressedInstagramDmReelZone(packageName)) {
            return
        }
        activeBlockedPackage = packageName
        val usedToday = hasUsedBreakToday(packageName)
        showTimeoutWall(
            loadAppLabel(packageName),
            loadAppIcon(packageName),
            allowBreak = rule.allowBreak && !usedToday,
            breakUsedToday = rule.allowBreak && usedToday,
        ) {
            dismissForBreak(packageName)
        }
        goHome(packageName)
    }

    private fun goHome(packageName: String) {
        selfTriggeredHomeAtMillis = System.currentTimeMillis()
        isAwaitingSelfTriggeredHomeBroadcast = true
        performGlobalAction(GLOBAL_ACTION_HOME)
        if (packageName in AUDIO_STOP_PACKAGES) {
            requestAudioFocus()
        }
    }

    private fun requestAudioFocus() {
        val manager = audioManager ?: return
        audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener {}
            .build()
        audioFocusRequest = request
        manager.requestAudioFocus(request)
        dispatchPauseKeyEvent(manager)
        manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
    }

    private fun dispatchPauseKeyEvent(manager: AudioManager) {
        val eventTime = SystemClock.uptimeMillis()
        manager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        manager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        manager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        val request = audioFocusRequest ?: return
        manager.abandonAudioFocusRequest(request)
        audioFocusRequest = null
    }

    private fun scheduleSelfTriggeredHomeGuardRetry(packageName: String, rule: AppRule) {
        if (selfTriggeredHomeGuardRetryJobs[packageName]?.isActive == true) {
            return
        }
        selfTriggeredHomeGuardRetryJobs[packageName] = serviceScope.launch {
            withContext(Dispatchers.Default) {
                delay(SELF_TRIGGERED_HOME_GUARD_MILLIS)
            }
            evaluateSurface(packageName, rule)
        }
    }

    private fun resetSurface(packageName: String) {
        surfaceEntries[packageName]?.let { entry ->
            entry.isInTarget = false
            entry.settleRetryJob?.cancel()
            entry.settleRetryJob = null
        }
    }

    private fun showTimeoutWall(
        appLabel: String,
        appIcon: ImageBitmap?,
        allowBreak: Boolean,
        breakUsedToday: Boolean,
        isDomainBlock: Boolean = false,
        lockReason: String? = null,
        onDismissForBreak: () -> Unit,
    ) {
        overlayController?.showTimeoutWall(
            appLabel = appLabel,
            appIcon = appIcon,
            dismissMinutes = DISMISS_MINUTES,
            holdMillis = HOLD_MILLIS,
            allowBreak = allowBreak,
            breakUsedToday = breakUsedToday,
            isDomainBlock = isDomainBlock,
            lockReason = lockReason,
            onDismissForBreak = onDismissForBreak,
            onExit = ::exitToHome,
        )
    }

    private fun hasActiveNetwork(): Boolean =
        ContextCompat.getSystemService(this, ConnectivityManager::class.java)?.activeNetwork != null

    private fun evaluateVpnGuard() {
        val controller = overlayController ?: return
        val isVpnDown = isVpnBlockingEnabled && !isVpnTunnelUp
        if (!isVpnDown) {
            vpnDownSinceMillis = 0L
            if (controller.kind == BlockOverlayController.OverlayKind.VPN_REQUIRED) {
                controller.hide()
            }
            if (System.currentTimeMillis() < goHomeAfterVpnUntilMillis) {
                goHomeAfterVpnUntilMillis = 0L
                leaveVaultAfterVpnActivation()
            }

            return
        }
        if (!hasActiveNetwork()) {
            vpnDownSinceMillis = 0L
            if (controller.kind == BlockOverlayController.OverlayKind.VPN_REQUIRED) {
                controller.hide()
            }

            return
        }
        if (powerManager?.isInteractive != true || controller.isShowing) {
            return
        }
        val foregroundPackage = rootInActiveWindow?.packageName?.toString()
        if (foregroundPackage == packageName || foregroundPackage == VPN_CONSENT_DIALOG_PACKAGE) {
            vpnDownSinceMillis = 0L

            return
        }
        val now = SystemClock.elapsedRealtime()
        if (vpnDownSinceMillis == 0L) {
            vpnDownSinceMillis = now

            return
        }
        if (now - vpnDownSinceMillis < VPN_GUARD_DELAY_MILLIS) {
            return
        }
        controller.showVpnRequired(onActivate = ::activateVpnFromOverlay)
    }

    private fun activateVpnFromOverlay() {
        vpnDownSinceMillis = 0L
        if (VpnService.prepare(this) == null) {
            VaultVpnService.restart(this)
            overlayController?.hide()

            return
        }
        goHomeAfterVpnUntilMillis = System.currentTimeMillis() + VPN_ACTIVATION_HOME_WINDOW_MILLIS
        overlayController?.hide()
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(VaultNotifications.EXTRA_RESTORE_VPN, true)
        runCatching { startActivity(intent) }
    }

    private fun exitToHome() {
        selfTriggeredHomeAtMillis = System.currentTimeMillis()
        activeBlockedPackage = null
        overlayController?.hide()
        performGlobalAction(GLOBAL_ACTION_HOME)
        abandonAudioFocus()
    }

    private fun isWithinSelfTriggeredHomeGuard(): Boolean =
        System.currentTimeMillis() - selfTriggeredHomeAtMillis < SELF_TRIGGERED_HOME_GUARD_MILLIS

    private fun guardSettingsScreen() {
        if (!isPasswordSet) {
            return
        }
        if (System.currentTimeMillis() < settingsUnlockedUntilMillis) {
            return
        }
        if (overlayController?.isShowing == true) {
            return
        }
        val root = activeScreen() ?: return
        if (root.packageName?.toString() !in SettingsGuard.watchedPackages) {
            return
        }
        val isDeviceAdminActive = SetupPermissions(this).isDeviceAdminActive()
        if (!SettingsGuard.isProtectedScreen(root, getString(R.string.app_name), isDeviceAdminActive)) {
            return
        }
        val repository = vaultRepository ?: return
        overlayController?.showVaultPrompt(
            message = "ENTER PASSCODE TO CHANGE PROTECTED SETTINGS",
            onVerify = { repository.verifyPassword(it) },
            onSuccess = {
                settingsUnlockedUntilMillis =
                    System.currentTimeMillis() + SETTINGS_UNLOCK_SECONDS * 1_000L
                serviceScope.launch {
                    repository.unlockSettingsFor(Duration.ofSeconds(SETTINGS_UNLOCK_SECONDS))
                }
                overlayController?.hide()
            },
            onLeave = {
                overlayController?.hide()
                performGlobalAction(GLOBAL_ACTION_HOME)
            },
        )
    private fun leaveVaultAfterVpnActivation() {
        serviceScope.launch {
            repeat(VPN_ACTIVATION_BACK_ATTEMPTS) {
                if (rootInActiveWindow?.packageName?.toString() != packageName) {
                    return@launch
                }
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(VPN_ACTIVATION_BACK_DELAY_MILLIS)
            }
        }
    }

    }

    private fun dismissForBreak(targetPackage: String) {
        val now = System.currentTimeMillis()
        allowedUntil[targetPackage] = now + DISMISS_MINUTES * 60_000L
        activeBlockedPackage = null
        overlayController?.hide()
        abandonAudioFocus()
        launchApp(targetPackage)
        serviceScope.launch {
            breakUsageRepository?.recordUsed(targetPackage, now)
        }
    }

    private fun isTemporarilyAllowed(targetPackage: String): Boolean {
        val until = allowedUntil[targetPackage] ?: return false
        if (until <= System.currentTimeMillis()) {
            allowedUntil.remove(targetPackage)

            return false
        }

        return true
    }

    private fun hasUsedBreakToday(targetPackage: String): Boolean {
        val lastUsedAtMillis = breakLastUsedAtMillisByPackage[targetPackage] ?: return false
        val zone = ZoneId.systemDefault()
        val lastUsedDate = Instant.ofEpochMilli(lastUsedAtMillis).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(zone).toLocalDate()

        return lastUsedDate == today
    }

    private fun recomputeMonitoredPackages() {
        val info = serviceInfo ?: return
        val monitored = buildSet {
            addAll(fullBlockRules.keys)
            addAll(surfaceRules.keys)
            addAll(timeRules.keys)
            addAll(usageTrackedPackages)
            if (isPasswordSet) {
                addAll(SettingsGuard.watchedPackages)
            }
            if (blockedDomains.isNotEmpty()) {
                addAll(BrowserGuard.watchedPackages)
            }
        }
        info.packageNames = if (monitored.isEmpty()) {
            arrayOf(packageName)
        } else {
            monitored.toTypedArray()
        }
        serviceInfo = info
    }

    private fun launchApp(targetPackage: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage) ?: return
        runCatching { startActivity(launchIntent) }
    }

    private fun loadAppLabel(targetPackage: String): String =
        runCatching {
            val applicationInfo = packageManager.getApplicationInfo(targetPackage, 0)
            packageManager.getApplicationLabel(applicationInfo).toString()
        }.getOrDefault(targetPackage)

    private fun loadAppIcon(targetPackage: String) =
        runCatching {
            packageManager.getApplicationIcon(targetPackage)
                .toBitmap(width = ICON_SIZE_PX, height = ICON_SIZE_PX)
                .asImageBitmap()
        }.getOrNull()

    companion object {
        fun componentName(packageName: String): String =
            "$packageName/${VaultAccessibilityService::class.java.name}"
    }
}
