package com.mi.onextbox.lsp

import android.app.NotificationChannel
import android.service.notification.StatusBarNotification
import com.mi.onextbox.diagnostics.RuntimeDiagnostics
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Transient archive view. Nothing here is persisted: the archived *rules* live in preferences,
 * while "currently looking at the archive" only exists for one shade session in the SystemUI
 * process and is dropped as soon as the shade closes or the process restarts.
 */
internal object NotificationArchiveView {
    @Volatile
    var active: Boolean = false
        private set

    fun set(value: Boolean) {
        if (active == value) return
        active = value
        NotificationArchiveHooker.refresh()
    }
}

/**
 * Hides archived notifications from the ordinary shade by taking over the stock suspension
 * filter instead of adding a renderer of our own.
 *
 * The pipeline already owns one filter instance per concern; the archive adapter adopts the
 * `IsSuspendedFilter` instance that [NotifPipeline.addPreGroupFilter] receives, then decides the
 * filter result itself. Adopting the stock instance keeps grouping, ranking, animation and
 * dismissal entirely inside the native list builder.
 */
internal object NotificationArchiveHooker {
    private const val TAG = "ONextBox-NotificationArchive"
    private const val PIPELINE = "com.android.systemui.statusbar.notification.collection.NotifPipeline"
    private const val ENTRY = "com.android.systemui.statusbar.notification.collection.NotificationEntry"
    private const val SUSPENDED_FILTER = "IsSuspendedFilter"
    private const val INVALIDATE_REASON = "ONextBox notification archive view changed"

    private class AdoptedFilter(val instance: Any, val invalidateList: Method?)

    private val adopted = CopyOnWriteArrayList<AdoptedFilter>()
    private val hookedMethods = ConcurrentHashMap.newKeySet<Method>()

    fun hook(loader: ClassLoader) = SystemUiHookActivation.installReversible(
        TAG, setOf(NotificationArchiveSettings.KEY, NotificationArchiveRules.STORAGE_KEY),
        NotificationArchiveSettings::enabledXposed,
    ) {
        RuntimeDiagnostics.measure("NotificationArchiveHooker.hook") { install(loader) }
    }

    private fun install(loader: ClassLoader) {
        runCatching {
            val entryType = ModernReflect.findClass(ENTRY, loader)
            // A re-activation keeps the previously adopted instances; reattach and refresh only.
            if (adopted.isNotEmpty()) {
                adopted.forEach { attach(it, entryType) }
                refresh()
                return@runCatching
            }
            val pipeline = ModernReflect.findClass(PIPELINE, loader)
            val addFilter = pipeline.declaredMethods.firstOrNull {
                it.name == "addPreGroupFilter" && it.parameterCount == 1
            } ?: error("NotifPipeline.addPreGroupFilter has an unexpected signature")
            ModernHookRegistry.installFastMigrating("$TAG:adopt", addFilter, 0, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching { adopt(chain.getArg(0), entryType) }
                    .onFailure { HookLog.w(TAG, "Pre-group filter adoption failed", it) }
                result
            })
            HookLog.i(TAG, "Native suspension filter adoption installed")
        }.onFailure {
            HookLog.w(TAG, "Notification archive unavailable; stock filtering retained", it)
        }
    }

    private fun adopt(candidate: Any?, entryType: Class<*>) {
        if (candidate == null || !isSuspendedFilter(candidate.javaClass)) return
        if (adopted.any { it.instance === candidate }) return
        adopted += AdoptedFilter(candidate, invalidateMethod(candidate.javaClass))
        attach(adopted.last(), entryType)
    }

    private fun isSuspendedFilter(type: Class<*>): Boolean {
        var current: Class<*>? = type
        while (current != null) {
            if (current.name.contains(SUSPENDED_FILTER)) return true
            if (current.interfaces.any { isSuspendedFilter(it) }) return true
            current = current.superclass
        }
        return false
    }

    private fun attach(filter: AdoptedFilter, entryType: Class<*>) {
        val method = shouldFilterOutMethod(filter.instance.javaClass, entryType) ?: return
        if (!hookedMethods.add(method)) return
        ModernHookRegistry.installFastMigrating(
            "$TAG:${method.declaringClass.name}", method, 0, XposedInterface.Hooker { chain ->
                val decision = decision(chain.getArg(0))
                if (decision == null) chain.proceed() else decision
            },
        )
    }

    private fun shouldFilterOutMethod(type: Class<*>, entryType: Class<*>): Method? {
        forEachInHierarchy(type) { current ->
            current.declaredMethods.firstOrNull { method ->
                method.name == "shouldFilterOut" && method.parameterCount == 2 &&
                    method.parameterTypes[0].isAssignableFrom(entryType) &&
                    method.parameterTypes[1].name == "long"
            }?.let { return it.makeAccessible() }
        }
        return null
    }

    private fun invalidateMethod(type: Class<*>): Method? {
        forEachInHierarchy(type) { current ->
            current.declaredMethods.firstOrNull {
                it.name == "invalidateList" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == String::class.java
            }?.let { return it.makeAccessible() }
        }
        return null
    }

    private inline fun forEachInHierarchy(type: Class<*>, block: (Class<*>) -> Unit) {
        var current: Class<*>? = type
        while (current != null) {
            block(current)
            current = current.superclass
        }
    }

    private fun Method.makeAccessible(): Method = apply { isAccessible = true }

    /** Returns null whenever the stock filter must decide. */
    private fun decision(entry: Any?): Boolean? {
        if (entry == null || !NotificationArchiveSettings.enabledXposed()) return null
        val archived = isArchived(entry) ?: return null
        return NotificationArchiveRules.hidden(archived, NotificationArchiveView.active)
    }

    private fun isArchived(entry: Any): Boolean? {
        val posted = runCatching { ModernReflect.callMethod(entry, "getSbn") }.getOrNull()
            as? StatusBarNotification ?: return null
        val channelId = runCatching {
            (ModernReflect.callMethod(entry, "getChannel") as? NotificationChannel)?.id
        }.getOrNull()
        val target = NotificationArchiveRules.target(posted.uid, posted.packageName, channelId) ?: return null
        return NotificationArchiveSettings.archivedXposed(target)
    }

    /** Rebuilds the list so a view switch takes effect immediately. */
    fun refresh() {
        adopted.forEach { filter ->
            val invalidate = filter.invalidateList ?: return@forEach
            runCatching { invalidate.invoke(filter.instance, INVALIDATE_REASON) }
                .onFailure { HookLog.w(TAG, "Archive list invalidation unavailable", it) }
        }
    }
}
