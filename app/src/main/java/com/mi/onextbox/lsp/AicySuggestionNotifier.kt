package com.mi.onextbox.lsp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.CalendarContract
import com.mi.onextbox.diagnostics.RuntimeDiagnostics

/**
 * Clipboard-driven Aicy scenes.
 *
 * The three pure-local scenes (web link, phone number, appointment) are evaluated inside the
 * SystemUI process, which holds `READ_CLIPBOARD_IN_BACKGROUND` and can therefore observe the
 * clipboard while the user is elsewhere. The result is delivered as a heads-up notification with a
 * single action, so the feature works without hooking any vendor suggestion pipeline.
 *
 * Two failure modes are handled explicitly instead of failing silently:
 *  - `ActivityThread.currentApplication()` can still be null when the module is attached very early;
 *    registration is retried on the main looper until it succeeds.
 *  - The action intent is never gated on `resolveActivity`, because SystemUI has narrow package
 *    visibility. Resolution is logged and the action is posted regardless.
 */
internal object AicySuggestionNotifier {
    private const val TAG = "ONextBox-AicySuggestion"
    private const val CHANNEL_ID = "onextbox_aicy_suggestions"
    private const val NOTIFICATION_ID = 0x0AC1
    private const val THROTTLE_MS = 1_500L
    private const val REPEAT_SUPPRESS_MS = 10_000L
    private const val RETRY_DELAY_MS = 700L
    private const val RETRY_LIMIT = 40
    private const val TITLE = "Aicy 建议"

    private var registered = false
    private var retries = 0
    private var lastNotificationAt = 0L
    private var lastKey: String? = null
    private var lastKeyAt = 0L

    fun hook(loader: ClassLoader) = SystemUiHookActivation.installReversible(
        TAG, AicySuggestionSettings.keys, AicySuggestionSettings::enabledXposed,
    ) {
        RuntimeDiagnostics.measure("AicySuggestionNotifier.hook") { install() }
    }

    private fun install() {
        if (registered) return
        runCatching {
            val context = currentContext() ?: error("SystemUI context is not ready")
            val clipboard = context.getSystemService(ClipboardManager::class.java)
                ?: error("ClipboardManager is unavailable")
            val handler = Handler(Looper.getMainLooper())
            clipboard.addPrimaryClipChangedListener {
                handler.post { onClipboardChanged(context) }
            }
            registered = true
            HookLog.i(TAG, "Clipboard suggestion listener installed")
        }.onFailure { error ->
            // Attach can happen before ActivityThread publishes the application instance.
            if (retries < RETRY_LIMIT) {
                retries++
                HookLog.i(TAG, "Clipboard listener retry $retries/${RETRY_LIMIT}: ${error.message}")
                Handler(Looper.getMainLooper()).postDelayed({ install() }, RETRY_DELAY_MS)
            } else {
                HookLog.w(TAG, "Clipboard suggestion listener unavailable after $RETRY_LIMIT retries", error)
            }
        }
    }

    private fun currentContext(): Context? = runCatching {
        val thread = HostClassLookup.load("android.app.ActivityThread")
        thread.getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()

    private fun onClipboardChanged(context: Context) {
        runCatching {
            if (!interactive(context)) {
                HookLog.i(TAG, "Clipboard changed while the screen is off; ignored")
                return
            }
            val text = readClip(context)
            if (text.isNullOrBlank()) {
                HookLog.i(TAG, "Clipboard changed but no text could be read")
                return
            }
            val match = AicyClipboardRules.classify(text)
            HookLog.i(TAG, "Clipboard len=${text.length} scene=${match?.kind?.sceneKey ?: "none"}")
            if (match == null) return
            if (!AicySuggestionSettings.activeXposed(match.kind.sceneKey)) {
                HookLog.i(TAG, "Scene ${match.kind.sceneKey} is switched off; nothing posted")
                return
            }
            if (throttled(match)) {
                HookLog.i(TAG, "Suggestion suppressed by throttle")
                return
            }
            post(context, match)
        }.onFailure { HookLog.w(TAG, "Suggestion delivery failed", it) }
    }

    private fun interactive(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }.getOrDefault(true)

    private fun readClip(context: Context): String? = runCatching {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        clip.getItemAt(0).coerceToText(context)?.toString()
    }.getOrNull()

    /** Debounces bursts and suppresses an immediate repeat of the same suggestion. */
    private fun throttled(match: AicyClipboardRules.Match): Boolean {
        val now = SystemClock.elapsedRealtime()
        val key = "${match.kind}:${match.value}"
        if (key == lastKey && now - lastKeyAt < REPEAT_SUPPRESS_MS) return true
        if (now - lastNotificationAt < THROTTLE_MS) return true
        lastKey = key
        lastKeyAt = now
        lastNotificationAt = now
        return false
    }

    private fun post(context: Context, match: AicyClipboardRules.Match) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager == null) {
            HookLog.w(TAG, "NotificationManager is unavailable in SystemUI")
            return
        }
        ensureChannel(manager)
        val action = actionFor(context, match)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(Icon.createWithResource(context, android.R.drawable.ic_dialog_info))
            .setContentTitle("$TITLE · ${label(match.kind)}")
            .setContentText(match.value.take(120))
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setShowWhen(false)
            .setTimeoutAfter(8_000L)
        action?.let { (text, pending) ->
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_send), text, pending,
                ).build(),
            )
        }
        val notification = builder.build()
        notification.flags = notification.flags or Notification.FLAG_ONLY_ALERT_ONCE
        runCatching { manager.notify(TAG, NOTIFICATION_ID, notification) }
            .onSuccess { HookLog.i(TAG, "Suggestion posted: ${match.kind.sceneKey} action=${action != null}") }
            .onFailure { HookLog.w(TAG, "NotificationManager rejected the suggestion", it) }
    }

    private fun ensureChannel(manager: NotificationManager) {
        val channel = NotificationChannel(CHANNEL_ID, TITLE, NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Scene suggestions from ONextBox"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun label(kind: AicyClipboardRules.Kind): String = when (kind) {
        AicyClipboardRules.Kind.WebLink -> "打开网址"
        AicyClipboardRules.Kind.Phone -> "拨打电话"
        AicyClipboardRules.Kind.Calendar -> "创建日程"
    }

    /**
     * Action intent plus its pending intent. Resolution is only logged: SystemUI cannot see every
     * package, so a null result here does not mean the intent is unusable.
     */
    private fun actionFor(
        context: Context,
        match: AicyClipboardRules.Match,
    ): Pair<String, PendingIntent>? {
        val intent = when (match.kind) {
            AicyClipboardRules.Kind.WebLink -> Intent(Intent.ACTION_VIEW, Uri.parse(match.value))
            AicyClipboardRules.Kind.Phone -> Intent(
                Intent.ACTION_DIAL,
                Uri.parse("tel:${match.value.filter { it.isDigit() || it == '+' }}"),
            )
            AicyClipboardRules.Kind.Calendar -> Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, match.value)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolvable = runCatching { intent.resolveActivity(context.packageManager) != null }
            .getOrDefault(false)
        HookLog.i(TAG, "Action resolvable=$resolvable for ${match.kind.sceneKey}")
        val pending = runCatching {
            PendingIntent.getActivity(
                context, NOTIFICATION_ID + match.kind.ordinal, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }.getOrNull() ?: return null
        return label(match.kind) to pending
    }
}
