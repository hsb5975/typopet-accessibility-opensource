package com.bluetag.typopet.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.bluetag.typopet.data.model.UserCurrency
import com.bluetag.typopet.data.repository.StatsRepository
import com.google.firebase.crashlytics.FirebaseCrashlytics
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

class TypingAccessibilityService : AccessibilityService() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface TypingServiceEntryPoint {
        fun statsRepository(): StatsRepository
        fun userRepository(): com.bluetag.typopet.data.repository.UserRepository
        fun preferencesManager(): com.bluetag.typopet.data.local.PreferencesManager
        fun dailyMissionManager(): com.bluetag.typopet.data.manager.DailyMissionManager
        fun currencyRepository(): com.bluetag.typopet.data.repository.CurrencyRepository
    }

    private lateinit var statsRepository: StatsRepository
    private lateinit var userRepository: com.bluetag.typopet.data.repository.UserRepository
    private lateinit var preferencesManager: com.bluetag.typopet.data.local.PreferencesManager
    private lateinit var dailyMissionManager: com.bluetag.typopet.data.manager.DailyMissionManager
    private lateinit var currencyRepository: com.bluetag.typopet.data.repository.CurrencyRepository

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private val dbSyncScope = CoroutineScope(Dispatchers.IO + Job()) // Separate scope for DB sync
    private var currentTypingCount = 0L
    private var lastSyncedCount = 0L // Track count already synced to Firestore
    private var lastPackageName = "unknown" // Track last app used for typing

    // Animation broadcasts are ALWAYS sent immediately (every keystroke)
    // Firestore sync happens every BATCH_SIZE keystrokes in BACKGROUND (non-blocking)
    // ⚠️ CRITICAL: BATCH_SIZE MUST BE 1 for friend real-time typing synchronization
    // DO NOT CHANGE THIS VALUE - friends need to see typing in real-time on their screen
    private val BATCH_SIZE = 1 // Sync every keystroke for real-time friend updates

    // Track last event timestamp (for duplicate detection, NOT for debouncing)
    // We don't use time-based debouncing because it can miss fast typing
    // Instead, we use text-based duplicate detection (same text within short time)
    private var lastEventTimestamp = 0L

    // Track last focused EditText to maintain focus state
    private var lastFocusedEditTextInfo: Pair<Int, Int>? = null // Store (x, y) position

    // Track last text content for Chrome/WebView detection (TEXT_SELECTION_CHANGED)
    private var lastTextContent: CharSequence? = null

    // Track Chrome focus state for key event interception
    private var isChromeInputFocused = false

    // Track current foreground app for pet hiding feature
    private var currentForegroundPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()

        // CRITICAL: Log service connection with multiple methods
        Log.e(TAG, "========================================")
        Log.e(TAG, "SERVICE CONNECTED - ERROR LEVEL LOG")
        Log.e(TAG, "========================================")
        android.util.Log.e(TAG, "SERVICE CONNECTED - android.util.Log")
        System.err.println("TypingAccessibilityService: SERVICE CONNECTED - System.err")

        // Log to Crashlytics
        FirebaseCrashlytics.getInstance().log("TypingAccessibilityService: onServiceConnected")

        // Get dependencies using Hilt EntryPoint
        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext,
                TypingServiceEntryPoint::class.java
            )
            statsRepository = entryPoint.statsRepository()
            userRepository = entryPoint.userRepository()
            preferencesManager = entryPoint.preferencesManager()
            dailyMissionManager = entryPoint.dailyMissionManager()
            currencyRepository = entryPoint.currencyRepository()

            Log.e(TAG, "Dependencies injected successfully")
            FirebaseCrashlytics.getInstance().log("TypingAccessibilityService: Dependencies injected successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inject dependencies", e)
            FirebaseCrashlytics.getInstance().apply {
                log("TypingAccessibilityService: Failed to inject dependencies")
                recordException(e)
            }
            throw e
        }

        // Load current typing count from Firestore (single source of truth)
        serviceScope.launch {
            try {
                val user = userRepository.observeCurrentUser()
                    .filterNotNull()
                    .first()

                // Always use Firestore count as single source of truth
                currentTypingCount = user.totalTypingCount
                lastSyncedCount = user.totalTypingCount

                Log.e(TAG, "Initialized count from Firestore: $currentTypingCount")

                // Send initial count to FloatingButtonService
                sendBroadcast(android.content.Intent(ACTION_TYPING_COUNT_UPDATED).apply {
                    setPackage(applicationContext.packageName)
                    putExtra(EXTRA_COUNT, currentTypingCount)
                    putExtra(EXTRA_INCREMENT, 0L)
                    putExtra(EXTRA_IS_TEXT_INPUT, false)
                    putExtra(EXTRA_PACKAGE_NAME, "system")
                })
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load initial count from Firestore: ${e.message}", e)
                FirebaseCrashlytics.getInstance().apply {
                    log("TypingAccessibilityService: Failed to load initial count from Firestore")
                    recordException(e)
                }
                currentTypingCount = 0L
                lastSyncedCount = 0L
            }
        }

        val info = AccessibilityServiceInfo().apply {
            // Listen to text changes and focus events FROM ALL APPS
            eventTypes = AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_FOCUSED or
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 100
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS

            // Monitor ALL apps (null = all packages)
            packageNames = null
        }

        serviceInfo = info
        Log.e(TAG, "Service info configured: eventTypes=${info.eventTypes}, packageNames=ALL")
        Log.e(TAG, "========================================")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) {
            Log.e(TAG, "ERROR: Received null event")
            return
        }

        Log.e(TAG, "*** ACCESSIBILITY EVENT: type=${event.eventType}, package=${event.packageName} ***")

        // Skip password fields for security
        if (event.isPassword) {
            Log.e(TAG, "SKIPPED: Password field")
            return
        }

        val packageName = event.packageName?.toString()
        if (packageName == null) {
            Log.e(TAG, "ERROR: Package name is null")
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val addedCount = event.addedCount
                val removedCount = event.removedCount

                Log.e(TAG, "TEXT_CHANGED: package=$packageName, added=$addedCount, removed=$removedCount")

                // Get source early to use in both typing and position tracking
                val source = event.source

                // Count every keyboard press as 1
                // Each TEXT_CHANGED event = 1 key press, regardless of addedCount/removedCount
                // This ensures consistent counting: "ㅇㅇㅇ" (3 key presses) = 3 events = 3 counts
                if (addedCount > 0) {
                    Log.d(TAG, "⌨️ Text input: package=$packageName, added=$addedCount, removed=$removedCount")

                    // ALWAYS count as 1, regardless of addedCount value
                    // Each keyboard press = 1 event = 1 count
                    handleTypingEvent(packageName, 1, isTextInput = true)
                }

                // Track EditText position (handles cases where focus event doesn't fire, like YouTube)
                if (source != null && source.isEditable) {
                    val rect = android.graphics.Rect()
                    source.getBoundsInScreen(rect)

                    val className = source.className?.toString() ?: ""
                    Log.d(TAG, "🔍 TEXT_CHANGED from editable view: className=$className, rect=$rect")

                    // If we don't have a last focused EditText, this is the first typing
                    if (lastFocusedEditTextInfo == null) {
                        // First typing - send initial position
                        lastFocusedEditTextInfo = Pair(rect.centerX(), rect.top)

                        val broadcastIntent = android.content.Intent(ACTION_EDITTEXT_FOCUSED).apply {
                            setPackage(applicationContext.packageName)
                            putExtra(EXTRA_EDITTEXT_X, rect.centerX())
                            putExtra(EXTRA_EDITTEXT_Y, rect.top)
                        }
                        sendBroadcast(broadcastIntent)

                        Log.d(TAG, "📍 First typing detected, sending EditText position: (${rect.centerX()}, ${rect.top}), className=$className")
                    } else {
                        // Check if position changed significantly (more than 50px)
                        val oldY = lastFocusedEditTextInfo!!.second
                        val newY = rect.top
                        val delta = newY - oldY
                        val positionChanged = kotlin.math.abs(delta) > 50

                        if (positionChanged) {
                            // Update saved position
                            lastFocusedEditTextInfo = Pair(rect.centerX(), rect.top)

                            // Send update broadcast
                            val broadcastIntent = android.content.Intent(ACTION_EDITTEXT_FOCUSED).apply {
                                setPackage(applicationContext.packageName)
                                putExtra(EXTRA_EDITTEXT_X, rect.centerX())
                                putExtra(EXTRA_EDITTEXT_Y, rect.top)
                            }
                            sendBroadcast(broadcastIntent)

                            Log.d(TAG, "📍 EditText position changed during typing: (${rect.centerX()}, ${rect.top}), delta=${delta}px (keyboard adjustment)")
                        }
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                val source = event.source
                val className = event.className?.toString() ?: ""

                // Check if focused view is any text input field (EditText, WebView input, custom input, etc.)
                val isTextInputField = source?.let { node ->
                    // Check multiple conditions to catch all types of text input fields
                    node.isEditable ||
                    className == "android.widget.EditText" ||
                    className.contains("EditText") ||
                    className.contains("Input") ||
                    className.contains("SearchView") || // SearchView and SearchAutoComplete
                    className.contains("SearchAutoComplete") ||
                    className.contains("Text") || // Catch custom text views
                    (node.isFocusable && className.contains("WebView"))
                } ?: false

                // Chrome special handling: Track focus state for key event interception
                if (packageName == "com.android.chrome") {
                    isChromeInputFocused = isTextInputField
                    Log.e(TAG, "🌐 Chrome focus state: $isChromeInputFocused, className=$className")
                }

                // Log all focus events for debugging
                Log.d(TAG, "🔍 VIEW_FOCUSED: className=$className, isEditable=${source?.isEditable}, isTextInputField=$isTextInputField, package=$packageName")

                if (isTextInputField) {
                    // Get the position of the input field
                    val rect = android.graphics.Rect()
                    source?.getBoundsInScreen(rect)

                    // Save last focused EditText position
                    lastFocusedEditTextInfo = Pair(rect.centerX(), rect.top)

                    // Send broadcast to FloatingButtonService
                    val broadcastIntent = android.content.Intent(ACTION_EDITTEXT_FOCUSED).apply {
                        setPackage(applicationContext.packageName)
                        putExtra(EXTRA_EDITTEXT_X, rect.centerX())
                        putExtra(EXTRA_EDITTEXT_Y, rect.top)
                    }
                    sendBroadcast(broadcastIntent)

                    Log.d(TAG, "📍 Broadcasting ACTION_EDITTEXT_FOCUSED: position=(${rect.centerX()}, ${rect.top}), className=$className, isEditable=${source?.isEditable}, package=$packageName, rect=$rect")
                } else {
                    // If focus moved to a non-input field, send focus cleared
                    lastFocusedEditTextInfo = null
                    val broadcastIntent = android.content.Intent(ACTION_EDITTEXT_FOCUS_CLEARED).apply {
                        setPackage(applicationContext.packageName)
                    }
                    sendBroadcast(broadcastIntent)
                    Log.d(TAG, "📍 Broadcasting ACTION_EDITTEXT_FOCUS_CLEARED: className=$className, package=$packageName")
                }
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // Detect app switch and broadcast for pet hiding feature
                val newPackageName = event.packageName?.toString()
                if (newPackageName != null && newPackageName != currentForegroundPackage) {
                    // App has changed - broadcast the new foreground app
                    currentForegroundPackage = newPackageName
                    sendBroadcast(android.content.Intent(ACTION_FOREGROUND_APP_CHANGED).apply {
                        setPackage(applicationContext.packageName)
                        putExtra(EXTRA_FOREGROUND_PACKAGE, newPackageName)
                    })
                    Log.d(TAG, "📱 Foreground app changed: $newPackageName")
                }

                // Check if an EditText still has focus before clearing
                val currentFocusedView = try {
                    rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to get focused view: ${e.message}")
                    null
                }

                val className = currentFocusedView?.className?.toString() ?: ""
                val hasEditTextFocus = currentFocusedView?.let { node ->
                    node.isEditable ||
                    className == "android.widget.EditText" ||
                    className.contains("EditText") ||
                    className.contains("Input") ||
                    className.contains("SearchView") ||
                    className.contains("SearchAutoComplete")
                } ?: false

                if (!hasEditTextFocus && lastFocusedEditTextInfo != null) {
                    // EditText lost focus - send focus cleared
                    lastFocusedEditTextInfo = null
                    sendBroadcast(android.content.Intent(ACTION_EDITTEXT_FOCUS_CLEARED).apply {
                        setPackage(applicationContext.packageName)
                    })
                    Log.d(TAG, "Window state changed - clearing focus (EditText no longer focused)")
                } else if (hasEditTextFocus) {
                    // EditText still has focus - keep it (don't send focus cleared)
                    Log.d(TAG, "Window state changed - keeping focus (EditText still focused, className=$className)")
                } else {
                    // No EditText was focused anyway
                    Log.d(TAG, "Window state changed - no EditText was focused")
                }

                currentFocusedView?.recycle()
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                // This event fires when text selection changes (e.g., cursor moves)
                // Used to detect typing in Chrome/WebView/YouTube where TYPE_VIEW_TEXT_CHANGED doesn't fire
                // IMPORTANT: Only use for Chrome/WebView/YouTube to avoid duplicate counting
                val isChromeOrWebView = packageName == "com.android.chrome" ||
                                       packageName == "com.google.android.youtube" ||
                                       packageName.contains("browser") ||
                                       packageName.contains("webview")

                if (!isChromeOrWebView) {
                    // Skip this event for non-browser apps (already handled by TYPE_VIEW_TEXT_CHANGED)
                    return
                }

                val source = event.source
                if (source != null && source.isEditable) {
                    val currentText = source.text?.toString() ?: ""
                    val previousText = lastTextContent?.toString() ?: ""

                    // Check if text actually changed (not just cursor movement)
                    if (currentText != previousText && currentText.length > previousText.length) {
                        val charsAdded = currentText.length - previousText.length
                        Log.e(TAG, "TEXT_SELECTION_CHANGED (Chrome/WebView/YouTube): package=$packageName, charsAdded=$charsAdded")
                        Log.d(TAG, "⌨️ Chrome/YouTube text input detected: '$previousText' → '$currentText'")

                        // Count as 1 keystroke (same as TYPE_VIEW_TEXT_CHANGED)
                        handleTypingEvent(packageName, 1L, isTextInput = true)

                        // Track EditText position (same as TYPE_VIEW_TEXT_CHANGED)
                        if (lastFocusedEditTextInfo == null) {
                            val rect = android.graphics.Rect()
                            source.getBoundsInScreen(rect)
                            lastFocusedEditTextInfo = Pair(rect.centerX(), rect.top)

                            val broadcastIntent = android.content.Intent(ACTION_EDITTEXT_FOCUSED).apply {
                                setPackage(applicationContext.packageName)
                                putExtra(EXTRA_EDITTEXT_X, rect.centerX())
                                putExtra(EXTRA_EDITTEXT_Y, rect.top)
                            }
                            sendBroadcast(broadcastIntent)
                            Log.d(TAG, "📍 Chrome/YouTube EditText position: (${rect.centerX()}, ${rect.top})")
                        }
                    }

                    // Update last text content
                    lastTextContent = currentText
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // This event fires when window content changes
                // Additional fallback for Chrome/WebView/YouTube typing detection
                if (packageName == "com.android.chrome" ||
                    packageName == "com.google.android.youtube" ||
                    packageName.contains("browser")) {
                    val source = event.source
                    if (source != null && source.isEditable) {
                        val currentText = source.text?.toString() ?: ""
                        val previousText = lastTextContent?.toString() ?: ""

                        // Only count if text increased (addition, not deletion)
                        if (currentText.length > previousText.length) {
                            Log.e(TAG, "WINDOW_CONTENT_CHANGED (Chrome/YouTube): package=$packageName")
                            Log.d(TAG, "⌨️ Chrome/YouTube content change: '$previousText' → '$currentText'")

                            // Count as 1 keystroke
                            handleTypingEvent(packageName, 1L, isTextInput = true)
                            lastTextContent = currentText
                        }
                    }
                }
            }
        }
    }

    private fun handleTypingEvent(packageName: String, count: Long, isTextInput: Boolean) {
        val currentTime = System.currentTimeMillis()

        // Log every typing event at ERROR level for visibility
        Log.e(TAG, ">>> TYPING EVENT RECEIVED <<<")
        Log.e(TAG, "Package: $packageName, Count: $count, TextInput: $isTextInput")

        // Update timestamp (used for duplicate detection in onAccessibilityEvent, NOT for debouncing here)
        lastEventTimestamp = currentTime
        lastPackageName = packageName // Track last app
        currentTypingCount += count

        Log.e(TAG, "Current total count: $currentTypingCount")

        // ===== IMMEDIATE: Send animation broadcast (NON-BLOCKING) =====
        // This happens INSTANTLY - UI responds immediately
        sendBroadcast(android.content.Intent(ACTION_TYPING_COUNT_UPDATED).apply {
            setPackage(applicationContext.packageName)
            putExtra(EXTRA_COUNT, currentTypingCount)
            putExtra(EXTRA_INCREMENT, count)
            putExtra(EXTRA_IS_TEXT_INPUT, isTextInput)
            putExtra(EXTRA_PACKAGE_NAME, packageName)
        })

        Log.e(TAG, "BROADCAST SENT - count=$currentTypingCount, increment=$count")

        // ===== BACKGROUND: Sync to Firestore (COMPLETELY INDEPENDENT) =====
        // This runs in separate coroutine - DOES NOT block animation
        if (currentTypingCount % BATCH_SIZE == 0L) {
            // Fire and forget - DB sync happens independently
            dbSyncScope.launch {
                updateTypingStats(packageName)
            }
            Log.e(TAG, "DB SYNC STARTED in background")
        }

        Log.e(TAG, ">>> TYPING EVENT COMPLETE <<<")
    }

    private suspend fun updateTypingStats(packageName: String) {
        // Calculate how many counts to sync
        val countToSync = currentTypingCount - lastSyncedCount

        if (countToSync > 0) {
            Log.d(TAG, "🔄 Syncing to Firestore: $countToSync counts (total: $currentTypingCount)")

            // ⚠️ CRITICAL: Update lastSyncedCount BEFORE Firestore call to prevent race condition
            // If we update AFTER, multiple concurrent coroutines can calculate the same countToSync
            // Example: keystroke 1 starts sync (countToSync=1), keystroke 2 starts sync (countToSync=2 because lastSyncedCount wasn't updated yet)
            val snapshotCount = currentTypingCount
            lastSyncedCount = snapshotCount

            try {
                statsRepository.recordTyping(
                    packageName = packageName,
                    count = countToSync
                )

                Log.d(TAG, "✅ Firestore sync successful: $countToSync counts (synced up to: $snapshotCount)")

                // Update daily typing count for mission tracking
                val user = userRepository.observeCurrentUser().filterNotNull().first()

                // Get current count before update
                val currentCurrency = currencyRepository.getUserCurrencyOnce(user.id).getOrNull()
                val today = java.time.LocalDate.now()
                    .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE)
                val wasCompleted = currentCurrency?.isTypingGoalCompleted(today) ?: false
                val previousCount = if (currentCurrency?.dailyTypingDate == today) {
                    currentCurrency.dailyTypingCount
                } else {
                    0L
                }

                // Update typing count
                val countResult = currencyRepository.incrementDailyTypingCount(user.id, countToSync)
                if (countResult.isSuccess) {
                    Log.d(TAG, "✅ Daily typing count updated: +$countToSync")

                    // Check if we just reached 1000 typing milestone
                    val newCount = previousCount + countToSync
                    if (!wasCompleted && newCount >= UserCurrency.DAILY_TYPING_GOAL) {
                        // Award 100 PAW for completing 1000 typing
                        val pawResult = dailyMissionManager.onTypingDetected(user.id, 100)
                        pawResult.onSuccess { earnedPaw ->
                            if (earnedPaw > 0) {
                                Log.d(TAG, "🎉 Completed 1000 typing milestone! Earned $earnedPaw PAW")
                            }
                        }.onFailure { error ->
                            Log.e(TAG, "❌ Failed to award typing milestone PAW: ${error.message}")
                        }
                    }
                } else {
                    Log.e(TAG, "❌ Failed to update daily typing count: ${countResult.exceptionOrNull()?.message}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "❌ Failed to update typing stats to Firestore", e)
                FirebaseCrashlytics.getInstance().apply {
                    setCustomKey("typing_count", currentTypingCount)
                    setCustomKey("count_to_sync", countToSync)
                    setCustomKey("package_name", packageName)
                    log("TypingAccessibilityService: Failed to sync typing stats to Firestore")
                    recordException(e)
                }
                // On error, rollback lastSyncedCount so we can retry
                lastSyncedCount -= countToSync
            }
        }
    }

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        // Only intercept key events when Chrome input is focused
        if (!isChromeInputFocused) {
            return super.onKeyEvent(event)
        }

        // Only count ACTION_DOWN to avoid double-counting
        if (event.action != android.view.KeyEvent.ACTION_DOWN) {
            return super.onKeyEvent(event)
        }

        // Get current foreground package
        val currentPackage = try {
            rootInActiveWindow?.packageName?.toString() ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }

        // Only process if Chrome is in foreground
        if (currentPackage != "com.android.chrome") {
            return super.onKeyEvent(event)
        }

        // Check if it's a typing key (letters, numbers, symbols, space, etc.)
        val isTypingKey = when {
            // Letters (a-z, A-Z)
            event.keyCode in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z -> true
            // Numbers (0-9)
            event.keyCode in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> true
            // Space
            event.keyCode == android.view.KeyEvent.KEYCODE_SPACE -> true
            // Period, comma, symbols
            event.keyCode == android.view.KeyEvent.KEYCODE_PERIOD -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_COMMA -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_SLASH -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_AT -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_POUND -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_STAR -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_PLUS -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_MINUS -> true
            event.keyCode == android.view.KeyEvent.KEYCODE_EQUALS -> true
            // Numpad
            event.keyCode in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 -> true
            else -> false
        }

        if (isTypingKey) {
            val keyChar = event.unicodeChar.toChar()
            Log.e(TAG, "🌐 Chrome KEY EVENT: keyCode=${event.keyCode}, char='$keyChar', package=$currentPackage")
            handleTypingEvent(currentPackage, 1L, isTextInput = true)
        }

        // Don't consume the event - let Chrome handle it normally
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        Log.d(TAG, "Typing Accessibility Service Interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        // Final update - sync remaining counts that haven't been synced yet
        val remainingCount = currentTypingCount - lastSyncedCount
        if (remainingCount > 0) {
            dbSyncScope.launch {
                try {
                    Log.d(TAG, "Finalizing session: syncing remaining $remainingCount counts from $lastPackageName (total: $currentTypingCount, synced: $lastSyncedCount)")
                    // Use recordTyping to ensure consistent data recording
                    statsRepository.recordTyping(
                        packageName = lastPackageName,
                        count = remainingCount
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to finalize session", e)
                }
            }
        } else {
            Log.d(TAG, "No remaining counts to sync on destroy")
        }

        // Cancel coroutine scopes
        serviceScope.cancel()
        dbSyncScope.cancel()
    }

    companion object {
        private const val TAG = "TypingAccessibility"
        const val ACTION_TYPING_COUNT_UPDATED = "com.typopet.TYPING_COUNT_UPDATED"
        const val EXTRA_COUNT = "count"
        const val EXTRA_INCREMENT = "increment"
        const val EXTRA_IS_TEXT_INPUT = "is_text_input"
        const val EXTRA_PACKAGE_NAME = "package_name"

        // EditText focus events
        const val ACTION_EDITTEXT_FOCUSED = "com.typopet.EDITTEXT_FOCUSED"
        const val ACTION_EDITTEXT_FOCUS_CLEARED = "com.typopet.EDITTEXT_FOCUS_CLEARED"
        const val EXTRA_EDITTEXT_X = "edittext_x"
        const val EXTRA_EDITTEXT_Y = "edittext_y"

        // Foreground app changed event (for pet hiding feature)
        const val ACTION_FOREGROUND_APP_CHANGED = "com.typopet.FOREGROUND_APP_CHANGED"
        const val EXTRA_FOREGROUND_PACKAGE = "foreground_package"
    }
}
