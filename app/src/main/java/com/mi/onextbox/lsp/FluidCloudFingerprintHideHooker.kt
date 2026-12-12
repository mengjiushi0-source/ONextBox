package com.mi.onextbox.lsp

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 1:1 port of the reference module's `FpIconOverlapFadeHook` (630 lines), restored from the C17
 * handoff package (`01_C17流体云/APK分析与映射/jadx源码/.../FpIconOverlapFadeHook.java`).
 *
 * Fades the under-display fingerprint icon out while a visible lock screen capsule actually
 * overlaps it, and fades it back in when the capsule moves away. Nothing is cropped and no insets
 * are touched: only `fpIconLayout.alpha` is animated, on the host's own optical update handler.
 * C17 default is on (`ConfigStore.java:753`).
 */
internal object FluidCloudFingerprintHideHooker {
    private const val TAG = "ONextBox-FluidTuning"

    // FpIconOverlapFadeHook.java:5-13
    private const val CLS_ANIM_HELPER = "com.oplus.systemui.notification.lockscreen.capsule.animtor.ContainerAnimatorViewHelper"
    private const val CLS_CAPSULE_CONFIG = "com.oplus.systemui.notification.lockscreen.config.CapsuleConfig"
    private const val CLS_CAPSULE_CONTAINER = "com.oplus.systemui.notification.lockscreen.capsule.NotificationCapsuleContainer"
    private const val CLS_CAPSULE_ITEM = "com.oplus.systemui.notification.lockscreen.capsule.CapsuleItemView"
    private const val CLS_EXT_STATE_MGR = "com.oplus.systemui.notification.lockscreen.statemanager.LockScreenNotificationExtStateManager"
    private const val CLS_FP_ICON = "com.oplus.systemui.biometrics.finger.udfps.OnScreenFingerprintIcon"
    private const val CLS_FP_UTILS = "com.oplus.systemui.biometrics.finger.KeyguardFingerprintUtils"
    private const val CLS_KGD_CB = "com.oplus.systemui.biometrics.finger.udfps.OnScreenFingerprintUiMech\$keyguardStateCallback\$1"
    private const val CLS_UI_MECH = "com.oplus.systemui.biometrics.finger.udfps.OnScreenFingerprintUiMech"

    private const val CONFIRM_DELAY_MS = 180L
    private const val FADE_IN_MS = 260f
    private const val FADE_OUT_MS = 220f
    private const val FRAME_STEP_MS = 8L

    @Volatile private var capsuleContainer: View? = null
    @Volatile private var capsuleItemClass: Class<*>? = null
    @Volatile private var classLoader: ClassLoader? = null
    @Volatile private var extStateManager: Any? = null
    @Volatile private var lastShouldHide: Boolean? = null
    @Volatile private var uiMech: Any? = null

    private var opticalAnimTask: Runnable? = null
    @Volatile private var animTarget = -1f
    private val mainHandler = Handler(Looper.getMainLooper())
    private val schedLock = Any()
    private val missing = Any()
    private val fieldCache = ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, Any>>()
    private val methodCache = ConcurrentHashMap<Class<*>, ConcurrentHashMap<String, Any>>()

    private val evalRunnable = Runnable { evaluateOnMainThread() }

    fun hook(loader: ClassLoader) {
        if (!LspConfig.isFluidCloudHideFpOnCapsuleXposed()) return
        install(loader)
    }

    fun install(loader: ClassLoader) {
        classLoader = loader
        capsuleItemClass = ModernReflect.findClassIfExists(CLS_CAPSULE_ITEM, loader)
        var ok = 0
        if (hookUiMech(loader)) ok++
        if (hookKeyguardCallback(loader)) ok++
        if (hookFpIcon(loader)) ok++
        if (hookCapsuleContainer(loader)) ok++
        if (hookAnimHelper(loader)) ok++
        if (hookExtStateMgr(loader)) ok++
        if (ok == 0) {
            HookLog.w(TAG, "FpIconOverlapFade hooks all failed")
        } else {
            HookLog.i(TAG, "[FluidTuning] FpIconOverlapFade hooks installed ($ok/6)")
        }
    }

    // ------------------------------------------------------------------- host hooks

    /** FpIconOverlapFadeHook.hookUiMech (:83-121). */
    private fun hookUiMech(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_UI_MECH, loader) ?: return false
        cls.declaredMethods.filter { it.name == "access\$initWindow" }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:fpfade:initWindow:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                (chain.getArg(0) ?: result)?.let {
                    uiMech = it
                    scheduleEvaluate()
                }
                result
            })
        }
        val after: (XposedInterface.Chain) -> Unit = { chain ->
            chain.thisObject?.let {
                uiMech = it
                scheduleEvaluate()
            }
        }
        listOf("updateFpIconAlphaRunnable", "onFpTouch").forEachIndexed { index, name ->
            val method = findMethod(cls, name, if (name == "onFpTouch") arrayOf<Class<*>>(Boolean::class.javaPrimitiveType!!) else emptyArray())
                ?: return@forEachIndexed
            ModernHookRegistry.installFast("$TAG:fpfade:$name:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                after(chain)
                result
            })
        }
        return true
    }

    /** FpIconOverlapFadeHook.hookKgdCallback (:123-144). */
    private fun hookKeyguardCallback(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_KGD_CB, loader) ?: return false
        val methods = cls.declaredMethods.filter { it.name == "onKeyguardShowingChanged" }
        if (methods.isEmpty()) return false
        methods.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:fpfade:kgd:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                if (uiMech == null) {
                    chain.thisObject?.let { readField(it, "this\$0")?.let { owner -> uiMech = owner } }
                }
                scheduleEvaluate()
                result
            })
        }
        return true
    }

    /** FpIconOverlapFadeHook.hookFpIcon (:146-168). */
    private fun hookFpIcon(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_FP_ICON, loader) ?: return false
        val method = findMethod(cls, "setVisibility", arrayOf<Class<*>>(Int::class.javaPrimitiveType!!)) ?: return false
        ModernHookRegistry.installFast("$TAG:fpfade:fpIconVisibility", method, XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            if (uiMech == null) {
                chain.thisObject?.let { readField(it, "onScreenFingerprintUiMech")?.let { mech -> uiMech = mech } }
            }
            scheduleEvaluate()
            result
        })
        return true
    }

    /** FpIconOverlapFadeHook.hookCapsuleContainer (:170-198). */
    private fun hookCapsuleContainer(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_CAPSULE_CONTAINER, loader) ?: return false
        var hooked = 0
        listOf("setShowing" to arrayOf<Class<*>>(Boolean::class.javaPrimitiveType!!), "setVisibility" to arrayOf<Class<*>>(Int::class.javaPrimitiveType!!))
            .forEach { (name, types) ->
                val method = findMethod(cls, name, types) ?: return@forEach
                ModernHookRegistry.installFast("$TAG:fpfade:capsule:$name", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? View)?.let {
                        capsuleContainer = it
                        scheduleEvaluate()
                    }
                    result
                })
                hooked++
            }
        return hooked > 0
    }

    /** FpIconOverlapFadeHook.hookAnimHelper (:200-223). */
    private fun hookAnimHelper(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_ANIM_HELPER, loader) ?: return false
        val methods = cls.declaredMethods.filter { it.name == "access\$updateChildren" }
        if (methods.isEmpty()) return false
        methods.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:fpfade:updateChildren:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                chain.getArg(0)?.let { arg -> (readField(arg, "hostView") as? View)?.let { capsuleContainer = it } }
                scheduleEvaluate()
                result
            })
        }
        return true
    }

    /** FpIconOverlapFadeHook.hookExtStateMgr (:225-245). */
    private fun hookExtStateMgr(loader: ClassLoader): Boolean {
        val cls = ModernReflect.findClassIfExists(CLS_EXT_STATE_MGR, loader) ?: return false
        val methods = cls.declaredMethods.filter { it.name == "goToExtState" }
        if (methods.isEmpty()) return false
        methods.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:fpfade:goToExtState:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { extStateManager = it }
                scheduleEvaluate()
                result
            })
        }
        return true
    }

    // ------------------------------------------------------------------ evaluation

    /** FpIconOverlapFadeHook.scheduleEvaluate (:247-263). */
    private fun scheduleEvaluate() {
        if (uiMech == null) return
        if (!LspConfig.isFluidCloudHideFpOnCapsuleXposed() && lastShouldHide == false) return
        synchronized(schedLock) {
            mainHandler.removeCallbacks(evalRunnable)
            mainHandler.post(evalRunnable)
            mainHandler.postDelayed(evalRunnable, CONFIRM_DELAY_MS)
        }
    }

    /** FpIconOverlapFadeHook.evaluateOnMainThread (:265-283). */
    private fun evaluateOnMainThread() {
        val mech = uiMech ?: return
        val shouldHide = runCatching { computeShouldHide(mech) }.getOrDefault(false)
        if (lastShouldHide != shouldHide) {
            lastShouldHide = shouldHide
            HookLog.i(TAG, "[FluidTuning] fpIconOverlapFade -> shouldHide=$shouldHide")
        }
        animateFpLayout(mech, if (shouldHide) 0f else 1f)
    }

    /** FpIconOverlapFadeHook.computeShouldHide (:285-315). */
    private fun computeShouldHide(obj: Any): Boolean {
        if (!LspConfig.isFluidCloudHideFpOnCapsuleXposed()) return false
        if (readBool(obj, "isShowFpWhenBouncer", false)) return false
        if (callNoArg(obj, "getScreenTurnedOff") == true) return false
        val updateMonitor = readField(obj, "keyguardUpdateMonitor") ?: return false
        if (!readBool(updateMonitor, "mKeyguardShowing", false)) return false
        val stateController = readField(obj, "keyguardStateController")
        if (stateController != null) {
            if (readBool(stateController, "mPrimaryBouncerShowing", false)) return false
            if (readBool(stateController, "mOccluded", false)) return false
        }
        val extState = readExtState(obj)
        if (extState == 0 || extState == 3) return false
        val container = capsuleContainer ?: return false
        if (!container.isAttachedToWindow || container.visibility != View.VISIBLE) return false
        if (container.alpha <= 0.05f) return false
        val group = container as? ViewGroup ?: return false

        val animatorHelper = callNoArg(container, "getAnimatorHelper")
        val ambient = animatorHelper?.let { callNoArg(it, "getAmbientState") }
        var immersiveCard: Any? = null
        if (ambient != null) {
            if (readBool(ambient, "isStackState", false)) return false
            immersiveCard = callNoArg(ambient, "getImmersiveCard")
        }
        val bottom = findVisibleBottomCapsule(group, immersiveCard) ?: return false
        val fpBounds = resolveFpVerticalBounds(obj, container)
        val fpTop = fpBounds[0]
        val fpBottom = fpBounds[1]
        if (fpBottom <= fpTop) return false
        val capsuleBounds = resolveCapsuleVerticalBounds(container, bottom)
        return capsuleBounds[0] < fpBottom + 8 && capsuleBounds[1] > fpTop - 8
    }

    /** FpIconOverlapFadeHook.readExtState (:317-337). */
    private fun readExtState(obj: Any): Int {
        var mgr = extStateManager
        if (mgr == null) {
            val lazy = readField(obj, "lockScreenNotificationExtStateManagerLazy")
            mgr = lazy?.let { callNoArg(it, "get") }
        }
        mgr ?: return -1
        val event = callNoArg(mgr, "getExtStateEvent") ?: return -1
        val value = callNoArg(event, "getValue") ?: return -1
        val state = callNoArg(value, "getNewState")
        return (state as? Number)?.toInt() ?: -1
    }

    /** FpIconOverlapFadeHook.findVisibleBottomCapsule (:343-367). */
    private fun findVisibleBottomCapsule(group: ViewGroup, immersiveCard: Any?): View? {
        val cls = capsuleItemClass
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index) ?: continue
            if (cls != null && !cls.isInstance(child)) continue
            if (child === immersiveCard) continue
            if (child.visibility != View.VISIBLE) continue
            val state = callNoArg(child, "getViewState")
            if (state == null) {
                if (child.alpha > 0.05f) return child
            } else if (!readBool(state, "hidden", false) && !readBool(state, "gone", false)) {
                return child
            }
        }
        return null
    }

    /** FpIconOverlapFadeHook.resolveFpVerticalBounds (:369-394). */
    private fun resolveFpVerticalBounds(obj: Any, view: View): IntArray {
        val pressed = readField(obj, "pressedIcon") as? View
        if (pressed != null && pressed.height > 0 && pressed.isAttachedToWindow) {
            val loc = IntArray(2)
            pressed.getLocationOnScreen(loc)
            return intArrayOf(loc[1], pressed.height + loc[1])
        }
        val computed = runCatching {
            val utils = ModernReflect.findClassIfExists(CLS_FP_UTILS, classLoader) ?: return@runCatching null
            val instance = utils.getField("INSTANCE").get(null)
            val marginBottom = (utils.getMethod("getIconMarginBottom").invoke(instance) as Number).toInt()
            val pressedSize = (utils.getMethod("getPressedIconSize").invoke(instance) as Number).toInt()
            val center = view.resources.displayMetrics.heightPixels - marginBottom
            val half = max(87, pressedSize / 2)
            intArrayOf(center - half, center + half)
        }.getOrNull()
        return computed ?: intArrayOf(0, 0)
    }

    /** FpIconOverlapFadeHook.resolveCapsuleVerticalBounds (:396-409). */
    private fun resolveCapsuleVerticalBounds(container: View, item: View): IntArray {
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)
        val itemHeight = readItemHeight(item)
        val marginBottom = (callNoArg(container, "getMarginBottom") as? Number)?.toInt() ?: -1
        if (marginBottom >= 0 && container.height > 0) {
            val bottom = loc[1] + container.height - marginBottom
            return intArrayOf(bottom - itemHeight, bottom)
        }
        val state = callNoArg(item, "getViewState")
        val translation = state?.let { readViewStateYTranslation(it, item.translationY) } ?: item.translationY
        val top = loc[1] + translation.roundToInt()
        return intArrayOf(top, itemHeight + top)
    }

    /** FpIconOverlapFadeHook.readItemHeight (:411-428). */
    private fun readItemHeight(view: View): Int {
        val fromConfig = runCatching {
            val config = ModernReflect.findClassIfExists(CLS_CAPSULE_CONFIG, classLoader) ?: return@runCatching null
            val value = config.getMethod("getItemHeight").invoke(config.getField("INSTANCE").get(null)) as Number
            value.toInt().takeIf { it > 0 }
        }.getOrNull()
        if (fromConfig != null) return fromConfig
        return if (view.height > 0) view.height else 120
    }

    /** FpIconOverlapFadeHook.animateFpLayout (:430-476). */
    private fun animateFpLayout(obj: Any, target: Float) {
        val layout = readField(obj, "fpIconLayout") as? View ?: return
        val handler = readField(obj, "opticalUiUpdateHandler") as? Handler ?: return
        handler.post {
            if (abs(animTarget - target) >= 0.001f || opticalAnimTask == null) {
                animTarget = target
                opticalAnimTask?.let { handler.removeCallbacks(it) }
                opticalAnimTask = null
                val start = layout.alpha
                if (abs(start - target) < 0.005f) {
                    layout.setAlpha(target)
                    return@post
                }
                val startedAt = SystemClock.uptimeMillis()
                val duration = if (target < start) FADE_OUT_MS else FADE_IN_MS
                val task = object : Runnable {
                    override fun run() {
                        if (abs(animTarget - target) > 0.001f) return
                        val fraction = (SystemClock.uptimeMillis() - startedAt) / duration
                        if (fraction >= 1f) {
                            layout.setAlpha(target)
                            opticalAnimTask = null
                        } else {
                            // Cubic ease-out, copied from the reference implementation.
                            val inverse = 1f - max(0f, fraction)
                            layout.setAlpha(start + (target - start) * (1f - inverse * inverse * inverse))
                            handler.postDelayed(this, FRAME_STEP_MS)
                        }
                    }
                }
                opticalAnimTask = task
                handler.post(task)
            }
        }
    }

    // -------------------------------------------------------------------- helpers

    private fun readViewStateAlpha(obj: Any, fallback: Float): Float =
        (callNoArg(obj, "getAlpha") as? Number)?.toFloat()
            ?: readFloat(obj, "alpha", readFloat(obj, "mAlpha", fallback))

    private fun readViewStateYTranslation(obj: Any, fallback: Float): Float =
        (callNoArg(obj, "getYTranslation") as? Number)?.toFloat()
            ?: readFloat(obj, "mYTranslation", readFloat(obj, "yTranslation", fallback))

    private fun callNoArg(obj: Any, name: String): Any? {
        val method = findMethod(obj.javaClass, name) ?: return null
        return runCatching { method.invoke(obj) }.getOrNull()
    }

    private fun readField(obj: Any, name: String): Any? {
        val field = findField(obj.javaClass, name) ?: return null
        return runCatching { field.get(obj) }.getOrNull()
    }

    private fun readBool(obj: Any, name: String, fallback: Boolean): Boolean {
        val field = findField(obj.javaClass, name) ?: return fallback
        return runCatching { field.getBoolean(obj) }.getOrDefault(fallback)
    }

    private fun readFloat(obj: Any, name: String, fallback: Float): Float {
        val field = findField(obj.javaClass, name) ?: return fallback
        return runCatching { field.getFloat(obj) }.getOrDefault(fallback)
    }

    private fun findField(cls: Class<*>?, name: String): Field? {
        if (cls == null) return null
        val cache = fieldCache.getOrPut(cls) { ConcurrentHashMap() }
        val hit = cache[name]
        if (hit != null) return if (hit === missing) null else hit as Field
        var target: Class<*>? = cls
        var found: Field? = null
        while (target != null && target != Any::class.java) {
            try {
                found = target.getDeclaredField(name).apply { isAccessible = true }
                break
            } catch (_: NoSuchFieldException) {
                target = target.superclass
            } catch (_: Throwable) {
                break
            }
        }
        cache[name] = found ?: missing
        return found
    }

    private fun findMethod(cls: Class<*>?, name: String, types: Array<Class<*>> = emptyArray()): Method? {
        if (cls == null) return null
        val key = name + types.joinToString("|") { it.name }
        val cache = methodCache.getOrPut(cls) { ConcurrentHashMap() }
        val hit = cache[key]
        if (hit != null) return if (hit === missing) null else hit as Method
        var target: Class<*>? = cls
        var found: Method? = null
        while (target != null && target != Any::class.java) {
            try {
                found = target.getDeclaredMethod(name, *types).apply { isAccessible = true }
                break
            } catch (_: NoSuchMethodException) {
                target = target.superclass
            } catch (_: Throwable) {
                break
            }
        }
        cache[key] = found ?: missing
        return found
    }
}