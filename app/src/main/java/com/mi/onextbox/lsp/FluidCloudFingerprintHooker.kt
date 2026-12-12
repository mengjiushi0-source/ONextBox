package com.mi.onextbox.lsp

import android.view.MotionEvent
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * 1:1 port of the reference module's `ImmersiveFpHook` (354 lines), which the shipped
 * "appearance only" build had dropped.
 *
 * Reference: `ImmersiveFpHook.java` in the C17 handoff package
 * (`01_C17流体云/APK分析与映射/jadx源码/io/github/nicochanyo/c17fpoverlap/ImmersiveFpHook.java`).
 * Every class name and hook site below is copied from it; only the hook API is adapted to
 * libxposed Modern API. C17 default is on (`ConfigStore.java:1241`).
 *
 * What it does: the immersive (music lock screen) state normally suppresses the under-display
 * fingerprint icon and swallows touches in that area. Clearing the "immersed" flags and letting
 * the FP touch handler take the gesture keeps the icon visible and the sensor working while the
 * immersive card is expanded.
 */
internal object FluidCloudFingerprintHooker {
    private const val TAG = "ONextBox-FluidTuning"

    // ImmersiveFpHook.java:5-9
    private const val CLS_BIO_CTRL = "com.oplus.systemui.biometrics.OplusBiometricAuthController"
    private const val CLS_EXT_STATE_COLLECTOR = "com.oplus.systemui.biometrics.OplusBiometricAuthController\$1\$1"
    private const val CLS_FP_CTRL = "com.oplus.systemui.biometrics.finger.udfps.OnScreenFpControl"
    private const val CLS_IMMERSIVE_TOUCH = "com.oplus.systemui.notification.lockscreen.immersive.OplusImmersiveTouchHandler"
    private const val CLS_UPDATE_ALPHA_RUNNABLE = "com.oplus.systemui.biometrics.finger.udfps.OnScreenFingerprintUiMech\$updateFpIconAlpha\$1"

    private val INT: Class<*> = Int::class.javaPrimitiveType!!
    private val BOOLEAN: Class<*> = Boolean::class.javaPrimitiveType!!

    private val ignoringFpTouch: MutableMap<Any, Boolean> =
        Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    @Volatile private var bioAuthController: Any? = null
    @Volatile private var extLazyField: Field? = null
    @Volatile private var getExtStateEventMethod: Method? = null
    @Volatile private var getNewStateMethod: Method? = null
    @Volatile private var getValueMethod: Method? = null
    @Volatile private var isFpIconVisibleMethod: Method? = null
    @Volatile private var isInFingerViewAreaMethod: Method? = null
    @Volatile private var lazyGetMethod: Method? = null
    @Volatile private var newStateField: Field? = null
    @Volatile private var this0Field: Field? = null

    private val notes = LinkedHashSet<String>()

    fun hook(loader: ClassLoader) {
        if (!LspConfig.isFluidCloudImmersiveFpEnabledXposed()) return
        install(loader)
    }

    fun install(loader: ClassLoader) {
        val results = listOf(
            runCatching { hookBioController(loader) },
            runCatching { hookOnScreenFpControl(loader) },
            runCatching { hookImmersiveTouchHandler(loader) },
            runCatching { hookPendingFpShow(loader) },
            runCatching { hookPanoramaImmersedGuard(loader) },
            runCatching { hookBiometricExtStateCollector(loader) },
        )
        val ok = results.count { it.getOrDefault(false) }
        // ImmersiveFpHook.install() (:25-32) tolerates partial installs; only a total miss is fatal.
        if (ok == 0) {
            HookLog.w(TAG, "ImmersiveFp hooks all failed: ${results.mapNotNull { it.exceptionOrNull()?.toString() }}")
        } else {
            HookLog.i(TAG, "[FluidTuning] ImmersiveFp hooks installed ($ok/6) ${notes.joinToString(",")}")
        }
    }

    // ---------------------------------------------------------------- bio controller

    /** ImmersiveFpHook.hookBioController (:34-58). */
    private fun hookBioController(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_BIO_CTRL, loader) ?: return false
        isFpIconVisibleMethod = findMethod(cls, "isFpIconVisible")
        isInFingerViewAreaMethod = findMethod(cls, "isInFingerViewArea", INT, INT)
        notes += "ctrl"

        findMethod(cls, "setImmersed", BOOLEAN)?.let { method ->
            ModernHookRegistry.installFast("$TAG:fp:setImmersed", method, XposedInterface.Hooker { chain ->
                chain.thisObject?.let { bioAuthController = it }
                chain.proceed()
            })
            notes += "setImmersed"
        }
        // isImmersedState() -> false while the knob is on, so nothing treats the card as immersed.
        findMethod(cls, "isImmersedState")?.let { method ->
            ModernHookRegistry.installFast("$TAG:fp:isImmersedState", method, XposedInterface.Hooker { chain ->
                chain.thisObject?.let { bioAuthController = it }
                if (LspConfig.isFluidCloudImmersiveFpEnabledXposed()) false else chain.proceed()
            })
            notes += "isImmersedState"
        }
        return true
    }

    // ------------------------------------------------------------- on screen fp control

    /** ImmersiveFpHook.hookOnScreenFpControl (:60-103). */
    private fun hookOnScreenFpControl(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_FP_CTRL, loader) ?: return false
        val bioCls = ModernReflect.findClassIfExists(CLS_BIO_CTRL, loader) ?: return false
        val controllerField = findField(cls, "oplusBiometricAuthController") ?: return false
        val isImmersedField = findField(bioCls, "isImmersed") ?: return false
        val method = findMethod(cls, "fpModeForCustom") ?: return false

        ModernHookRegistry.installFast("$TAG:fp:fpModeForCustom", method, XposedInterface.Hooker { chain ->
            if (!LspConfig.isFluidCloudImmersiveFpEnabledXposed()) return@Hooker chain.proceed()
            var restored: Any? = null
            runCatching {
                val controller = controllerField.get(chain.thisObject) ?: return@runCatching
                bioAuthController = controller
                if (isImmersedField.getBoolean(controller)) {
                    isImmersedField.setBoolean(controller, false)
                    restored = controller
                }
            }
            try {
                chain.proceed()
            } finally {
                // ImmersiveFpHook.java:88-96 restores the flag after the call so the host keeps its
                // own state; only the duration of fpModeForCustom sees it cleared.
                restored?.let { runCatching { isImmersedField.setBoolean(it, true) } }
            }
        })
        notes += "fpModeForCustom"
        return true
    }

    // ------------------------------------------------------------ immersive touch handler

    /** ImmersiveFpHook.hookImmersiveTouchHandler (:105-139). */
    private fun hookImmersiveTouchHandler(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_IMMERSIVE_TOUCH, loader) ?: return false
        val method = findMethod(cls, "onTouchEvent", MotionEvent::class.java) ?: return false

        ModernHookRegistry.installFast("$TAG:fp:onTouchEvent", method, XposedInterface.Hooker { chain ->
            if (!LspConfig.isFluidCloudImmersiveFpEnabledXposed()) return@Hooker chain.proceed()
            val event = chain.getArg(0) as? MotionEvent ?: return@Hooker chain.proceed()
            val self = chain.thisObject ?: return@Hooker chain.proceed()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ignoringFpTouch.remove(self)
                    val controller = bioAuthController ?: return@Hooker chain.proceed()
                    if (!isFpVisibleAndHit(controller, event)) return@Hooker chain.proceed()
                    ignoringFpTouch[self] = true
                    false
                }
                else -> {
                    if (ignoringFpTouch[self] == true) {
                        if (event.actionMasked == MotionEvent.ACTION_UP ||
                            event.actionMasked == MotionEvent.ACTION_CANCEL
                        ) {
                            ignoringFpTouch.remove(self)
                        }
                        false
                    } else {
                        chain.proceed()
                    }
                }
            }
        })
        notes += "onTouchEvent"
        return true
    }

    // ------------------------------------------------------------------- pending fp show

    /** ImmersiveFpHook.hookPendingFpShow (:141-168). */
    private fun hookPendingFpShow(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_BIO_CTRL, loader) ?: return false
        var count = 0
        for (name in listOf("setPendingFpShow", "setPendingFpState")) {
            val method = findMethod(cls, name, BOOLEAN) ?: continue
            ModernHookRegistry.installFast("$TAG:fp:$name", method, XposedInterface.Hooker { chain ->
                if (LspConfig.isFluidCloudImmersiveFpEnabledXposed() && chain.getArg(0) == true) {
                    chain.proceed(arrayOf<Any?>(false))
                } else {
                    chain.proceed()
                }
            })
            count++
        }
        if (count > 0) notes += "pending($count)"
        return count > 0
    }

    // -------------------------------------------------------------- panoramic aod guard

    /**
     * ImmersiveFpHook.hookPanoramaImmersedGuard (:170-262).
     *
     * Walks `this$0 -> lockScreenExtStateControllerLazy.get() -> getExtStateEvent().getValue()`,
     * and zeroes `newState` (== 2 means "immersed") for the duration of the alpha runnable.
     */
    private fun hookPanoramaImmersedGuard(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_UPDATE_ALPHA_RUNNABLE, loader) ?: return false
        val run = findMethod(cls, "run") ?: return false
        this0Field = findField(cls, "this\$0")

        ModernHookRegistry.installFast("$TAG:fp:updateFpIconAlpha", run, XposedInterface.Hooker { chain ->
            if (!LspConfig.isFluidCloudImmersiveFpEnabledXposed()) return@Hooker chain.proceed()
            val self = chain.thisObject ?: return@Hooker chain.proceed()
            val owner = runCatching {
                val field = this0Field?.takeIf { it.declaringClass.isInstance(self) }
                    ?: findField(self.javaClass, "this\$0")?.also { this0Field = it }
                field?.get(self)
            }.getOrNull() ?: return@Hooker chain.proceed()

            val eventValue = runCatching {
                val lazy = extLazyField?.takeIf { it.declaringClass.isInstance(owner) }
                    ?: findField(owner.javaClass, "lockScreenExtStateControllerLazy")?.also { extLazyField = it }
                val controller = lazy?.get(owner) ?: return@runCatching null
                val get = lazyGetMethod?.takeIf { it.declaringClass.isInstance(controller) }
                    ?: findMethod(controller.javaClass, "get")?.also { lazyGetMethod = it }
                val state = get?.invoke(controller) ?: return@runCatching null
                val event = getExtStateEventMethod?.takeIf { it.declaringClass.isInstance(state) }
                    ?: findMethod(state.javaClass, "getExtStateEvent")?.also { getExtStateEventMethod = it }
                val eventObj = event?.invoke(state) ?: return@runCatching null
                val getValue = getValueMethod?.takeIf { it.declaringClass.isInstance(eventObj) }
                    ?: findMethod(eventObj.javaClass, "getValue")?.also { getValueMethod = it }
                val value = getValue?.invoke(eventObj) ?: return@runCatching null
                val field = newStateField?.takeIf { it.declaringClass.isInstance(value) }
                    ?: findField(value.javaClass, "newState")?.also { newStateField = it }
                if (field == null || field.getInt(value) != 2) null else value to field
            }.getOrNull() ?: return@Hooker chain.proceed()

            val (value, field) = eventValue
            field.setInt(value, 0)
            try {
                chain.proceed()
            } finally {
                runCatching { field.setInt(value, 2) }
            }
        })
        notes += "updateFpIconAlpha"
        return true
    }

    // --------------------------------------------------------- biometric ext state emit

    /** ImmersiveFpHook.hookBiometricExtStateCollector (:264-300). */
    private fun hookBiometricExtStateCollector(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_EXT_STATE_COLLECTOR, loader) ?: return false
        val unit = runCatching {
            val unitCls = ModernReflect.findClassIfExists("kotlin.Unit", loader)
            unitCls?.getField("INSTANCE")?.get(null)
        }.getOrNull() ?: return false

        cls.declaredMethods.filter { it.name == "emit" }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:fp:emit:$index", method, XposedInterface.Hooker { chain ->
                if (!LspConfig.isFluidCloudImmersiveFpEnabledXposed()) return@Hooker chain.proceed()
                val arg = chain.getArg(0) ?: return@Hooker chain.proceed()
                val newState = runCatching {
                    val method = getNewStateMethod?.takeIf { it.declaringClass.isInstance(arg) }
                        ?: findMethod(arg.javaClass, "getNewState")?.also { getNewStateMethod = it }
                    method?.invoke(arg) as? Int
                }.getOrNull()
                if (newState == 2) unit else chain.proceed()
            })
        }
        notes += "extStateEmit"
        return true
    }

    // ------------------------------------------------------------------------- helpers

    /** ImmersiveFpHook.isFpVisibleAndHit (:302-321). */
    private fun isFpVisibleAndHit(controller: Any, event: MotionEvent): Boolean = runCatching {
        val visible = isFpIconVisibleMethod?.invoke(controller) as? Boolean ?: false
        if (!visible) return@runCatching false
        val inside = isInFingerViewAreaMethod?.invoke(
            controller,
            Math.round(event.rawX),
            Math.round(event.rawY),
        ) as? Boolean ?: false
        inside
    }.getOrDefault(false)

    /** ImmersiveFpHook.findField (:323-337). */
    private fun findField(cls: Class<*>, name: String): Field? {
        var target: Class<*>? = cls
        while (target != null) {
            try {
                return target.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                target = target.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    /** ImmersiveFpHook.findMethod (:339-353). */
    private fun findMethod(cls: Class<*>, name: String, vararg types: Class<*>): Method? {
        var target: Class<*>? = cls
        while (target != null) {
            try {
                return target.getDeclaredMethod(name, *types).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                target = target.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }
}