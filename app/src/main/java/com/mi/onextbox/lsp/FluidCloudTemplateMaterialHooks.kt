package com.mi.onextbox.lsp

import android.os.Bundle
import android.view.View
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.HotReloadLifecycle
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Uses the plugin's content-background controls, including embedded Seedling renderers. */
internal object FluidCloudTemplateMaterialHooks {
    private const val CONTENT = "disableContentBgColor"
    private const val BACKGROUND = "disableBgColor"

    private class State(val original: Bundle) {
        var applied = false
        var view: WeakReference<View>? = null
    }

    fun install(
        loader: ClassLoader,
        prefix: String,
        material: FluidCloudNotificationMaterial,
        enabled: () -> Boolean,
        logged: (String, String) -> Unit,
        report: (String, Throwable) -> Unit,
    ) {
        val states = WeakHashMap<Any, State>()
        HotReloadLifecycle.registerReplay("$prefix:template-state",
            capture = { states.map { (wrapper, state) -> arrayOf(wrapper, Bundle(state.original)) }.toTypedArray() },
            replay = { saved ->
                (saved as? Array<*>)?.forEach { item ->
                    val values = item as? Array<*> ?: return@forEach
                    val wrapper = values.getOrNull(0) ?: return@forEach
                    val original = values.getOrNull(1) as? Bundle ?: return@forEach
                    states[wrapper] = State(Bundle(original))
                }
            })
        // Seedling.p/t/u obtain their view through f() again. Never reenter configuration updates.
        val dispatching = ThreadLocal<Boolean>()
        fun expanded(wrapper: Any): Boolean = FluidCloudMaterialRules.isExpandedTemplate(
            (Reflect.callMethod(wrapper, "d") as? Enum<*>)?.name,
        )
        fun state(wrapper: Any): State = states.getOrPut(wrapper) {
            val native = runCatching { Reflect.getObjectField(wrapper, "f") as? Bundle }.getOrNull()
            val ui = runCatching {
                Reflect.callMethod(Reflect.getObjectField(Reflect.getObjectField(wrapper, "c")!!, "e"), "getValue")
            }.getOrNull()
            State(Bundle().apply {
                putInt(CONTENT, native?.getInt(CONTENT, 0) ?: 0)
                putBoolean(BACKGROUND, ui?.let { Reflect.getObjectField(it, "F") as? Boolean }
                    ?: native?.getBoolean(BACKGROUND, false) ?: false)
            })
        }
        fun unified(original: Bundle): Bundle = Bundle(original).apply {
            putInt(CONTENT, 1)
            putBoolean(BACKGROUND, true)
            // Keep native light flags intact: they also control the card's edge stroke.
        }
        fun remember(original: Bundle, incoming: Bundle) {
            if (incoming.containsKey(CONTENT)) original.putInt(CONTENT, incoming.getInt(CONTENT))
            if (incoming.containsKey(BACKGROUND)) original.putBoolean(BACKGROUND, incoming.getBoolean(BACKGROUND))
        }

        fun apply(wrapper: Any, view: View, cardContainer: Boolean = false) {
            if (dispatching.get() == true || (!cardContainer && !expanded(wrapper))) return
            val current = state(wrapper)
            val use = enabled() && material.available(view)
            if (current.applied == use && (!use || current.view?.get() === view)) return
            dispatching.set(true)
            try {
                val config = if (use) unified(current.original) else Bundle(current.original)
                Reflect.callMethod(wrapper, "p", config)
                if (wrapper.javaClass.name.endsWith(".seedling.origin.F")) {
                    Reflect.callMethod(wrapper, "t", config.getInt(CONTENT))
                } else {
                    // DefaultViewWrapper.t is empty. This is the native UIConfig transform.
                    val transform = Reflect.newInstance(
                        Reflect.findClass("com.oplus.systemui.livealert.classic.origin.g", loader),
                        10, config.getBoolean(BACKGROUND),
                    )
                    Reflect.callMethod(Reflect.getObjectField(wrapper, "c"), "p", transform)
                }
                current.applied = use
                current.view = WeakReference(view)
                if (use) logged("content:${wrapper.javaClass.name}",
                    "Content-background override applied to ${wrapper.javaClass.simpleName}; native edge/light flags preserved")
            } finally {
                dispatching.remove()
            }
        }

        fun firstView(holder: Any?): View? {
            if (holder == null) return null
            if (holder is View) return holder
            for (field in holder.javaClass.declaredFields) {
                if (!View::class.java.isAssignableFrom(field.type)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(holder) as? View
                }.getOrNull()
                if (value != null) return value
            }
            return null
        }

        /** C17 re-obfuscated the holder fields; identify the wrapper factory by its shape. */
        fun findInteractor(holder: Any?): Any? {
            if (holder == null) return null
            for (field in holder.javaClass.declaredFields) {
                if (field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(holder)
                }.getOrNull() ?: continue
                val factory = runCatching {
                    value.javaClass.declaredMethods.any {
                        it.name == "F" && it.parameterCount == 1 && it.parameterTypes[0] == View::class.java
                    }
                }.getOrDefault(false)
                if (factory) return value
            }
            return null
        }

        // The container path also covers built-in templates whose wrapper f() has been
        // inlined. Unlike enum size alone, these hosts definitively identify expanded cards.
        for ((hostName, methodName, itemField, viewField, repoField) in listOf(
            listOf("com.oplus.systemui.plugins.seedling.card.ui.view.CardView", "h", "h", "c", "d"),
            listOf("com.oplus.systemui.plugins.seedling.card.ui.view.InstantContainer", "u", "n", "d", "e"),
        )) runCatching {
            val host = Reflect.findClass(hostName, loader)
            val method = host.declaredMethods.single { it.name == methodName }
            ModernHookRegistry.installFast("$prefix:contentHost:$hostName", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    val receiver = requireNotNull(chain.thisObject)
                    val item = Reflect.getObjectField(receiver, itemField)
                    // C17 renamed the holder fields, so fall back to shape-based resolution.
                    val view = item?.let { runCatching { Reflect.getObjectField(it, viewField) as? View }.getOrNull() }
                        ?: firstView(item) ?: firstView(receiver) ?: return@runCatching
                    val repo = item?.let { runCatching { Reflect.getObjectField(it, repoField) }.getOrNull() }
                    val interactor = repo?.let { runCatching { Reflect.getObjectField(it, "a") }.getOrNull() }
                        ?: findInteractor(receiver) ?: findInteractor(item) ?: return@runCatching
                    val wrapper = Reflect.callMethod(interactor, "F", view) ?: return@runCatching
                    apply(wrapper, view, cardContainer = true)
                }.onFailure { report("Cannot configure expanded content host: $hostName", it) }
                result
            })
            ModernHookRuntime.requireModule().deoptimize(method)
        }.onFailure { report("Expanded content host unavailable: $hostName", it) }

        // C16 named the three wrappers; C17 re-obfuscated them into r8.by0 / r8.j00 and renamed
        // the configuration entry point from p to o. Resolve each host by shape and bind whatever
        // it actually exposes, so a rename degrades to fewer hooks instead of none.
        val wrapperNames = listOf(
            "com.oplus.systemui.livealert.seedling.origin.F",
            "com.oplus.systemui.livealert.classic.origin.o",
            "com.oplus.systemui.livealert.notification.origin.e",
            "com.oplus.systemui.plugins.r8.by0",
            "com.oplus.systemui.plugins.r8.j00",
        )
        var installedWrappers = 0
        for (name in wrapperNames) runCatching {
            val target = Reflect.findClassIfExists(name, loader) ?: return@runCatching
            // C16 seedling wrapper kept its own flag semantics; every other host is classic-shaped.
            val seedling = name.endsWith(".F")
            val getView = target.declaredMethods.firstOrNull {
                it.name == "f" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) &&
                    it.returnType == View::class.java
            } ?: return@runCatching
            ModernHookRegistry.installFast("$prefix:content:$name", getView, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val view = result as? View ?: return@Hooker result
                val wrapper = chain.thisObject ?: return@Hooker result
                if (dispatching.get() == true) return@Hooker result
                runCatching {
                    apply(wrapper, view)
                }.onFailure { report("Cannot update native template background: $name", it) }
                result
            })
            // C16 called this p(Bundle); the C17 wrappers only expose o(Bundle).
            val update = target.declaredMethods.firstOrNull {
                it.name in setOf("p", "o") && it.parameterTypes.contentEquals(arrayOf(Bundle::class.java)) &&
                    it.returnType == Void.TYPE
            } ?: return@runCatching
            ModernHookRegistry.installFast("$prefix:contentConfig:$name", update, XposedInterface.Hooker { chain ->
                val wrapper = chain.thisObject ?: return@Hooker chain.proceed()
                if (dispatching.get() == true) return@Hooker chain.proceed()
                val args = runCatching {
                    if (!expanded(wrapper)) return@runCatching null
                    val incoming = chain.getArg(0) as Bundle
                    remember(state(wrapper).original, incoming)
                    if (!enabled() || !material.ready()) return@runCatching null
                    chain.args.toTypedArray().also { it[0] = unified(incoming) }
                }.onFailure { report("Cannot preserve template background config: $name", it) }.getOrNull()
                if (args == null) chain.proceed() else chain.proceed(args)
            })
            target.declaredMethods.firstOrNull {
                it.name == "t" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            }?.let { method ->
                ModernHookRegistry.installFast("$prefix:contentFlag:$name:t", method, XposedInterface.Hooker { chain ->
                    val wrapper = chain.thisObject ?: return@Hooker chain.proceed()
                    if (dispatching.get() == true) return@Hooker chain.proceed()
                    val args = runCatching {
                        if (!expanded(wrapper)) return@runCatching null
                        val original = state(wrapper).original
                        val incoming = chain.getArg(0) as Int
                        original.putInt(CONTENT, incoming)
                        if (!seedling) original.putBoolean(BACKGROUND, incoming != 0)
                        if (!enabled() || !material.ready()) return@runCatching null
                        chain.args.toTypedArray().also { it[0] = 1 }
                    }.onFailure { report("Cannot preserve template background flag: $name:t", it) }.getOrNull()
                    if (args == null) chain.proceed() else chain.proceed(args)
                })
            }
            // The obfuscated wrappers inline these helpers in rendering/configuration callers.
            target.declaredMethods.filter { it.name in listOf("f", "p", "o", "J", "t") }.forEach {
                runCatching { ModernHookRuntime.requireModule().deoptimize(it) }
            }
            installedWrappers++
        }.onFailure { report("Native content-background hook unavailable: $name", it) }
        if (installedWrappers == 0) {
            report("Native content-background hook unavailable: all wrappers", NoSuchMethodException("f(boolean)"))
        } else {
            logged("content:wrappers", "Native template wrappers bound ($installedWrappers)")
        }
    }
}
