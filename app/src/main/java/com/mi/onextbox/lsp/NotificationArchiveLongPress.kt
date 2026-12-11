package com.mi.onextbox.lsp

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.service.notification.StatusBarNotification
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface

/**
 * Long-press on a notification row opens the archive menu, matching the reference module's
 * interaction: the rule is written for the notification's channel when it has one, otherwise for
 * the whole app, and the settings screen reads the same rules so both stay in sync.
 *
 * SystemUI cannot write the module's remote preferences, so the choice is posted to
 * [ARCHIVE_ACTION] and the module app persists it; the app then publishes the new rule set through
 * the framework snapshot, which repaints the shade.
 *
 * Hook target, verified in the installed SystemUI dex:
 * `com.android.systemui.statusbar.notification.row.NotificationGutsManager`
 * `openGuts(Landroid/view/View;IILcom/android/systemui/plugins/statusbar/NotificationMenuRowPlugin$MenuItem;)Z`
 *
 * "Notification settings" re-posts the long press with [bypass] set, so the native guts still open
 * exactly as before; the archive menu never removes access to the stock UI.
 */
internal object NotificationArchiveLongPress {
    private const val TAG = "ONextBox-NotificationArchive"
    private const val OWNER = "notification-archive:long-press"
    private const val GUTS = "com.android.systemui.statusbar.notification.row.NotificationGutsManager"
    private const val ACTION = "com.mi.onextbox.action.ARCHIVE_RULE"
    private const val MODULE_PACKAGE = "com.mi.onextbox"

    @Volatile
    private var bypass = false

    fun hook(loader: ClassLoader) = SystemUiHookActivation.installReversible(
        OWNER,
        setOf(NotificationArchiveSettings.KEY),
        NotificationArchiveSettings::enabledXposed,
    ) { install(loader) }

    private fun install(loader: ClassLoader) {
        runCatching {
            val type = ModernReflect.findClass(GUTS, loader)
                ?: error("NotificationGutsManager is absent")
            val openGuts = type.declaredMethods.firstOrNull {
                it.name == "openGuts" && it.parameterCount == 4
            } ?: error("NotificationGutsManager.openGuts has an unexpected signature")
            ModernHookRegistry.installFastMigrating(
                "$TAG:guts", openGuts, 0, XposedInterface.Hooker { chain ->
                    if (bypass) {
                        bypass = false
                        return@Hooker chain.proceed()
                    }
                    if (!NotificationArchiveSettings.enabledXposed()) return@Hooker chain.proceed()
                    val consumed = runCatching { showMenu(chain.getArg(0) as? View) }.getOrDefault(false)
                    if (consumed) true else chain.proceed()
                },
            )
            HookLog.i(TAG, "Long-press archive menu installed")
        }.onFailure { HookLog.w(TAG, "Long-press archive menu unavailable", it) }
    }

    private fun showMenu(view: View?): Boolean {
        if (view == null) return false
        val context = view.context ?: return false
        if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            Toast.makeText(context, "解锁后可管理收纳规则", Toast.LENGTH_SHORT).show()
            return true
        }
        val sbn = statusBarNotification(view) ?: return false
        val channelId = channelIdOf(view)
        val target = NotificationArchiveRules.target(sbn.uid, sbn.packageName, channelId) ?: return false
        val archived = NotificationArchiveSettings.archivedXposed(target)
        val appLabel = sbn.packageName.substringAfterLast('.')
        val scope = if (channelId.isNullOrBlank()) appLabel else "$appLabel · $channelId"
        val toggle = if (archived) "取消收纳「$scope」" else "收纳「$scope」"

        val popup = PopupWindow(context)
        val column = column(context)
        column.addView(item(context, toggle) {
            popup.dismiss()
            send(context, target, !archived)
            Toast.makeText(
                context,
                if (archived) "已取消收纳" else "已收纳，下拉后可在通知收纳视图查看",
                Toast.LENGTH_SHORT,
            ).show()
        })
        column.addView(item(context, "通知设置") {
            popup.dismiss()
            // Re-post the long press so the stock guts open unchanged.
            bypass = true
            if (!view.performLongClick()) bypass = false
        })
        popup.contentView = column
        popup.isOutsideTouchable = true
        popup.isFocusable = true
        popup.setBackgroundDrawable(ColorDrawable(0xF2FFFFFF.toInt()))
        popup.elevation = 12f * context.resources.displayMetrics.density
        popup.showAsDropDown(view, 0, -view.height / 3, Gravity.CENTER_HORIZONTAL)
        return true
    }

    private fun send(context: Context, target: NotificationArchiveRules.Target, archived: Boolean) {
        runCatching {
            context.sendBroadcast(
                Intent(ACTION)
                    .setPackage(MODULE_PACKAGE)
                    .putExtra("uid", target.uid)
                    .putExtra("pkg", target.packageName)
                    .putExtra("channel", target.channelId)
                    .putExtra("archived", archived),
            )
        }.onFailure { HookLog.w(TAG, "Unable to publish archive rule", it) }
    }

    private fun column(context: Context): LinearLayout {
        val density = context.resources.displayMetrics.density
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (6 * density).toInt(), (16 * density).toInt(), (6 * density).toInt())
        }
    }

    private fun item(context: Context, text: String, action: () -> Unit): View {
        val density = context.resources.displayMetrics.density
        val value = TypedValue()
        val color = if (context.theme.resolveAttribute(android.R.attr.textColorPrimary, value, true)) {
            if (value.resourceId != 0) runCatching { context.getColor(value.resourceId) }
                .getOrDefault(value.data) else value.data
        } else Color.BLACK
        return TextView(context).apply {
            this.text = text
            textSize = 15f
            setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (14 * density).toInt(), 0, (14 * density).toInt())
            isClickable = true
            setOnClickListener { action() }
        }
    }

    private fun statusBarNotification(view: View): StatusBarNotification? = runCatching {
        val entry = ModernReflect.callMethod(view, "getEntry")
        ModernReflect.callMethod(entry, "getSbn") as? StatusBarNotification
    }.getOrNull()

    private fun channelIdOf(view: View): String? = runCatching {
        val entry = ModernReflect.callMethod(view, "getEntry")
        (ModernReflect.callMethod(entry, "getChannel") as? NotificationChannel)?.id
    }.getOrNull()
}
