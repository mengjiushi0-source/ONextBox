package com.mi.onextbox.lsp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Persists archive rules chosen from the SystemUI long-press menu.
 *
 * SystemUI cannot write the module's remote preferences, so it posts the choice here and this
 * receiver stores it through the normal preference path, which republishes the framework snapshot.
 */
class ArchiveRuleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val packageName = intent.getStringExtra("pkg")?.takeIf { it.isNotBlank() } ?: return
        val uid = intent.getIntExtra("uid", -1)
        if (uid < 0) return
        val channelId = intent.getStringExtra("channel")?.takeIf { it.isNotBlank() }
        val archived = intent.getBooleanExtra("archived", false)
        val app = context.applicationContext
        val pending = goAsync()
        Thread({
            runCatching {
                NotificationArchiveSettings.setArchived(app, uid, packageName, channelId, archived)
            }
            pending.finish()
        }, "ONextBox-ArchiveRule").start()
    }

    private companion object {
        const val ACTION = "com.mi.onextbox.action.ARCHIVE_RULE"
    }
}
