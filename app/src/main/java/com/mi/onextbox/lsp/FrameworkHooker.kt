
package com.mi.onextbox.lsp

import android.app.Notification
import android.content.Context
import android.content.res.Resources
import android.util.TypedValue
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect as XposedHelpers
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

object FrameworkHooker {
    private const val TAG = "ONextBox-LSP"

    private const val M_GET_DIMENSION_PIXEL_SIZE = "getDimensionPixelSize"
    private const val M_GET_KEY_AOD_ALL_DAY_SUPPORT_SETTINGS = "getKeyAodAllDaySupportSettings"

    private const val PACKAGE_SYSTEM = "system"
    private const val PACKAGE_LAUNCHER = "com.android.launcher"
    private const val PACKAGE_OPLUS_AOD = "com.oplus.aod"

    private val recentTaskDimenNames = FeatureSliderRules.recentRadiusResourceNames
    @Volatile
    private var cachedRecentTaskDimenIds: Set<Int> = emptySet()

    private val helperClassNames = listOf(
        "com.android.server.notification.OplusNotificationFixHelper",
        "com.android.server.notification.OplusNotificationManagerExtImpl",
        "com.android.server.notification.NotificationManagerServiceExtImpl",
        "com.android.server.notification.OplusNotificationManagerServiceExtImpl"
    )

    private val installedHookKeys = HashSet<String>()

    fun hook(packageName: String, classLoader: ClassLoader?, colorOs16: Boolean = false): Boolean {
        var totalHooks = 0
        when (packageName) {
            PACKAGE_SYSTEM -> {
                val featureState = readFrameworkFeatureState()

                if (featureState.nativeNotifyIcon) {
                    totalHooks += installHookGroup("native notification icon") {
                        hookNativeNotifyIcon(classLoader = classLoader, packageName = packageName)
                    }
                }
                log("Framework feature snapshot: nativeIcon=${featureState.nativeNotifyIcon}")
            }

            PACKAGE_LAUNCHER -> {
                if (LspConfig.isRecentTaskRadiusEnabledXposed()) {
                    totalHooks += hookRecentTaskViewRadius(
                        classLoader = classLoader,
                        packageName = packageName
                    )
                }
            }

            PACKAGE_OPLUS_AOD -> {
                if (LspConfig.isAodAllDayUnlockEnabledXposed()) {
                    totalHooks += hookAodSettingsSupport(
                        classLoader = classLoader,
                        packageName = packageName
                    )
                }
            }
        }
        return totalHooks > 0
    }

/** Isolated feature installation, one incompatible Hook cannot block the remaining groups. */
    private inline fun installHookGroup(name: String, block: () -> Int): Int {
        return runCatching(block)
            .onFailure { error ->
                log(
                    "Framework $name hook installation failed: " +
                        "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                )
            }
            .getOrDefault(0)
    }

    private data class FrameworkFeatureState(
        val nativeNotifyIcon: Boolean,
    )

    private fun readFrameworkFeatureState(): FrameworkFeatureState {
        return FrameworkFeatureState(
            nativeNotifyIcon = runCatching {
                LspConfig.isNativeNotifyIconEnabledXposed()
            }.getOrDefault(true),
        )
    }

    private fun hookNativeNotifyIcon(classLoader: ClassLoader?, packageName: String): Int {
        var hookedMethods = 0
        helperClassNames.forEach { className ->
            val hookClass = findClassAnyLoader(className, classLoader) ?: return@forEach
            val targetMethods = hookClass.declaredMethods.filter { method ->
                method.name.equals("fixSmallIcon", ignoreCase = true) &&
                    method.parameterTypes.size == 4 &&
                    method.parameterTypes[0] == Notification::class.java
            }
            targetMethods.forEach { method ->
                if (hookFixSmallIcon(method)) {
                    hookedMethods++
                }
            }
            if (targetMethods.isNotEmpty()) {
                log("Framework native-icon hook: $className (${targetMethods.size}) in $packageName")
            }
        }
        return hookedMethods
    }

    private fun hookRecentTaskViewRadius(classLoader: ClassLoader?, packageName: String): Int {
        val hookKey = "recent_task_radius|resources|getDimensionPixelSize"
        if (!addHookKeyIfAbsent(hookKey)) return 1

        val resourcesClass = findClassAnyLoader("android.content.res.Resources", classLoader)
        if (resourcesClass == null) {
            removeHookKey(hookKey)
            log("Recent task radius hook miss: Resources class not found in $packageName")
            return 0
        }

        val targetMethods = resourcesClass.declaredMethods.filter { method ->
            method.name == M_GET_DIMENSION_PIXEL_SIZE &&
                method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == Integer.TYPE &&
                method.returnType == Integer.TYPE
        }
        if (targetMethods.isEmpty()) {
            removeHookKey(hookKey)
            log("Recent task radius hook miss: Resources#getDimensionPixelSize not found in $packageName")
            return 0
        }

        targetMethods.forEach { method ->
            ModernHookRegistry.installFast(
                key = "framework:recent-task-radius:${method.toGenericString()}",
                executable = method,
                hooker = XposedInterface.Hooker { chain ->
                    val originalResult = chain.proceed()
                    if (!LspConfig.isRecentTaskRadiusEnabledXposed()) return@Hooker originalResult

                    val requestId = chain.getArg(0) as? Int ?: return@Hooker originalResult
                    val resources = chain.thisObject as? Resources ?: return@Hooker originalResult
                    val matchedIds = resolveRecentTaskDimenIds(resources)
                    if (matchedIds.isEmpty() || requestId !in matchedIds) return@Hooker originalResult
                    val recentTaskRadiusDp = LspConfig.getRecentTaskRadiusDpXposed()
                    if (recentTaskRadiusDp == FeatureSliderRules.SYSTEM_DEFAULT.toFloat()) return@Hooker originalResult

                    TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        recentTaskRadiusDp,
                        resources.displayMetrics
                    ).toInt()
                },
            )
        }
        log("Recent task radius hooks installed in $packageName: methods=${targetMethods.size}")
        return targetMethods.size
    }

    private fun hookAodSettingsSupport(classLoader: ClassLoader?, packageName: String): Int {
        val installed = if (
            tryHookFastFromJadx(
                className = "com.oplus.aod.util.SettingsUtils",
                classLoader = classLoader,
                methodName = M_GET_KEY_AOD_ALL_DAY_SUPPORT_SETTINGS,
                parameters = arrayOf(
                    Context::class.java,
                    Integer.TYPE
                ),
            ) { 1 }
        ) {
            1
        } else {
            0
        }
        if (installed > 0) {
            log("AOD settings support hook installed in $packageName")
        }
        return installed
    }

    private fun tryHookFastFromJadx(
        className: String,
        classLoader: ClassLoader?,
        methodName: String,
        parameters: Array<Any> = emptyArray(),
        intercept: (XposedInterface.Chain) -> Any?,
    ): Boolean {
        return installResolvedHook(
            className = className,
            classLoader = classLoader,
            methodName = methodName,
            parameters = parameters,
        ) { hookKey, method ->
            ModernHookRegistry.installFast(
                "framework:$hookKey",
                method,
                XposedInterface.Hooker(intercept),
            )
        }
    }

    private inline fun installResolvedHook(
        className: String,
        classLoader: ClassLoader?,
        methodName: String,
        parameters: Array<Any>,
        install: (String, Method) -> Unit,
    ): Boolean {
        val paramsKey = parameters.joinToString(",") { param ->
            when (param) {
                is Class<*> -> param.name
                is String -> param
                else -> param.toString()
            }
        }
        val hookKey = "method|$className|$methodName|$paramsKey"
        if (!addHookKeyIfAbsent(hookKey)) return true

        candidateLoaders(classLoader).forEach { loader ->
            val success = runCatching {
                val targetClass = XposedHelpers.findClass(className, loader)
                val parameterTypes = parameters.map { parameter ->
                    when (parameter) {
                        is Class<*> -> parameter
                        is String -> XposedHelpers.findClass(parameter, loader)
                        else -> error("Unsupported parameter type: $parameter")
                    }
                }.toTypedArray()
                val method = XposedHelpers.findMethodExact(targetClass, methodName, parameterTypes)
                install(hookKey, method)
            }.isSuccess
            if (success) return true
        }

        removeHookKey(hookKey)
        return false
    }

    private fun hookFixSmallIcon(method: Method): Boolean {
        val key = "native_notify|${method.toGenericString()}"
        if (!addHookKeyIfAbsent(key)) return false
        ModernHookRegistry.installFast(
            key = "framework:$key",
            executable = method,
            hooker = XposedInterface.Hooker { chain ->
                if (!LspConfig.isNativeNotifyIconEnabledXposed()) {
                    chain.proceed()
                } else {
                    NativeNotifyIconRules.buildSupplementResultForArgsXposed(
                        args = chain.args,
                        returnType = method.returnType,
                    ) ?: defaultResult(method.returnType)
                }
            },
        )
        return true
    }

    private fun addHookKeyIfAbsent(key: String): Boolean {
        synchronized(installedHookKeys) {
            if (installedHookKeys.contains(key)) return false
            installedHookKeys.add(key)
            return true
        }
    }

    private fun removeHookKey(key: String) {
        synchronized(installedHookKeys) {
            installedHookKeys.remove(key)
        }
    }

    private fun findClassAnyLoader(className: String, classLoader: ClassLoader?): Class<*>? =
        XposedHelpers.findClassInAnyLoader(className, classLoader)

    private fun resolveRecentTaskDimenIds(resources: Resources): Set<Int> {
        val cached = cachedRecentTaskDimenIds
        if (cached.isNotEmpty()) return cached

        val ids = recentTaskDimenNames.mapNotNull { name ->
            val id = resources.getIdentifier(name, "dimen", PACKAGE_LAUNCHER)
            if (id != 0) id else null
        }.toSet()
        if (ids.isNotEmpty()) {
            cachedRecentTaskDimenIds = ids
        }
        return ids
    }

    private fun candidateLoaders(primary: ClassLoader?): List<ClassLoader?> = XposedHelpers.hostLoaders(primary)

    private fun defaultResult(returnType: Class<*>): Any? {
        return when (returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> 0.toChar()
            java.lang.Void.TYPE -> null
            else -> null
        }
    }

    private fun log(message: String) {
        HookLog.i(TAG, message)
    }
}
