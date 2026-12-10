package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import java.io.File
import java.util.zip.ZipFile

/**
 * Resolves the native SystemUI symbols the appearance tuning layer depends on.
 *
 * SystemUI itself is not obfuscated, but the package a class lives in, its class names and its
 * signatures can still move on a monthly OTA. The reference module (C17 fluid cloud 1.1.4) solved
 * exactly that with tiered resolution, so this mirrors the shape:
 *
 *   Tier 1 — resolve the known class names, then verify the expected member is really there.
 *   Tier 3 — scan the SystemUI APK's `classes*.dex`, collect every `com.oplus.systemui.*` class and
 *            pick the one whose members structurally match. Names then become optional.
 *
 * Tier 2 (a hand-maintained old-name → new-name table) is intentionally skipped: SystemUI is not
 * obfuscated, so a renamed class is a one-off, and guessing a name is worse than scanning.
 *
 * A [Targets.summary] is always produced; the caller logs it once so a later failure can be read
 * off the log instead of guessed.
 */
internal class FluidCloudTargetResolver {

    /** Resolved symbols; null means neither tier could supply it. */
    class Targets(
        val blurManager: Class<*>?,
        val blurMode: Class<*>?,
        val platformBlurManager: Class<*>?,
        val mediaSeedlingUpdate: java.lang.reflect.Method?,
        /** Names of the symbols that could not be resolved, for the summary line. */
        val missing: List<String>,
    ) {
        fun summary(): String {
            fun tag(name: String, present: Boolean) = if (present) "$name=ok" else "$name=MISS"
            return listOf(
                tag("blur", blurManager != null),
                tag("mode", blurMode != null),
                tag("platformBlur", platformBlurManager != null),
                tag("seedling", mediaSeedlingUpdate != null),
            ).joinToString(" ")
        }

        val isComplete: Boolean
            get() = blurManager != null && platformBlurManager != null && mediaSeedlingUpdate != null
    }

    fun resolve(loader: ClassLoader, diagnose: (String, Throwable) -> Unit): Targets {
        val scanNames = scanSystemUiClassNames(loader, SUFFIX, diagnose)
        if (scanNames.isEmpty()) {
            diagnose(
                "SystemUI symbol scan produced nothing; falling back to known class names",
                IllegalStateException("no scanned class matched $SUFFIX"),
            )
        }

        val blurManager = resolveBlurManager(loader, scanNames)
        val blurMode = resolveBlurMode(loader, scanNames)
        val platformBlurManager = resolvePlatformBlurManager(loader, scanNames)
        val seedlingUpdate = resolveMediaSeedlingUpdate(loader, scanNames)

        val missing = buildList {
            if (blurManager == null) add("blur")
            if (blurMode == null) add("mode")
            if (platformBlurManager == null) add("platformBlur")
            if (seedlingUpdate == null) add("seedling")
        }
        return Targets(blurManager, blurMode, platformBlurManager, seedlingUpdate, missing)
    }

    // --------------------------------------------------------------- symbols

    /** The class that declares `requireBlurProxyForView`. */
    private fun resolveBlurManager(loader: ClassLoader, scanNames: List<String>): Class<*>? {
        val declared = { cls: Class<*> -> cls.declaredMethods.any { it.name == METHOD_REQUIRE_PROXY } }
        Reflect.findClassIfExists(CLS_BLUR_MANAGER, loader)?.takeIf(declared)?.let { return it }
        return firstScanMatch(loader, scanNames, declared)
    }

    /** Only used to filter getter parameter types; a miss simply relaxes that filter. */
    private fun resolveBlurMode(loader: ClassLoader, scanNames: List<String>): Class<*>? {
        Reflect.findClassIfExists(CLS_BLUR_MODE, loader)?.let { return it }
        return firstScanMatch(loader, scanNames) { cls ->
            cls.isEnum || cls.name.contains("BlurMode", ignoreCase = true)
        }
    }

    /** A class that declares any of the highlight getters. */
    private fun resolvePlatformBlurManager(loader: ClassLoader, scanNames: List<String>): Class<*>? {
        val declared = { cls: Class<*> -> cls.declaredMethods.any { HIGHLIGHT_GETTERS.contains(it.name) } }
        Reflect.findClassIfExists(CLS_PLATFORM_BLUR_MANAGER, loader)?.takeIf(declared)?.let { return it }
        return firstScanMatch(loader, scanNames, declared)
    }

    /**
     * The media seedling update method.
     *
     * The module's existing resolver hard-`check`s the signature, so a drift there throws; that is
     * tolerated here and allowed to fall through to the scan instead of aborting the probe.
     */
    private fun resolveMediaSeedlingUpdate(
        loader: ClassLoader,
        scanNames: List<String>,
    ): java.lang.reflect.Method? {
        runCatching { FluidCloudMediaTargets.resolve(loader).update }
            .getOrNull()
            ?.takeIf { it.name == METHOD_UPDATE_SEEDLINGS }
            ?.let { return it }
        return scanNames.firstNotNullOfOrNull { name ->
            Reflect.findClassIfExists(name, loader)
                ?.declaredMethods
                ?.firstOrNull { it.name == METHOD_UPDATE_SEEDLINGS }
        }
    }

    private fun firstScanMatch(
        loader: ClassLoader,
        scanNames: List<String>,
        predicate: (Class<*>) -> Boolean,
    ): Class<*>? = scanNames.firstNotNullOfOrNull { name ->
        Reflect.findClassIfExists(name, loader)?.takeIf(predicate)
    }

    // ------------------------------------------------------------- dex scan

    /**
     * Collects `com.oplus.systemui.*` class names from whichever APK the loader reports.
     *
     * The class loader string carries the zip path (plugin and nested loaders included); a fixed
     * path list covers the standard install layout when it does not.
     */
    private fun scanSystemUiClassNames(
        loader: ClassLoader,
        prefix: String,
        diagnose: (String, Throwable) -> Unit,
    ): List<String> {
        val apkPath = locateApk(loader) ?: return emptyList()
        val names = ArrayList<String>(1024)
        try {
            ZipFile(File(apkPath)).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("classes") &&
                        entry.name.endsWith(".dex") && !entry.name.contains("/")
                    ) {
                        zip.getInputStream(entry).use { input ->
                            DexClassNames.read(input.readBytes(), prefix, names)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            diagnose("SystemUI DEX scan failed for $apkPath", error)
        }
        return names
    }

    private fun locateApk(loader: ClassLoader): String? {
        var current: ClassLoader? = loader
        for (depth in 0 until 4) {
            val text = current?.toString() ?: break
            val matcher = APK_PATTERN.matcher(text)
            while (matcher.find()) {
                val path = matcher.group(if (matcher.group(1) != null) 1 else 2) ?: continue
                if (File(path).isFile) return path
            }
            current = current.parent
        }
        return CANDIDATE_APKS.firstOrNull { File(it).isFile }
    }

    /** Minimal DEX reader: walks class_defs → type_ids → string_ids and keeps `L…;` entries. */
    private object DexClassNames {
        fun read(bytes: ByteArray, prefix: String, out: MutableList<String>) {
            if (bytes.size < 112) return
            if (bytes[0] != 0x64.toByte() || bytes[1] != 0x65.toByte() ||
                bytes[2] != 0x78.toByte() || bytes[3] != 0x0A.toByte()
            ) {
                return
            }
            val stringIdsSize = leInt(bytes, 56)
            val stringIdsOff = leInt(bytes, 60)
            val typeIdsSize = leInt(bytes, 64)
            val typeIdsOff = leInt(bytes, 68)
            val classDefsSize = leInt(bytes, 96)
            val classDefsOff = leInt(bytes, 100)
            if (stringIdsSize <= 0 || typeIdsSize <= 0 || classDefsSize <= 0) return
            if (stringIdsOff < 0 || typeIdsOff < 0 || classDefsOff < 0) return
            if (classDefsOff + classDefsSize * 32 > bytes.size) return

            for (index in 0 until classDefsSize) {
                // class_def_item: class_idx is the first u4; each item is 32 bytes.
                val classIdx = leInt(bytes, classDefsOff + index * 32)
                if (classIdx < 0 || classIdx >= typeIdsSize) continue
                val descriptorIdx = leInt(bytes, typeIdsOff + classIdx * 4)
                if (descriptorIdx < 0 || descriptorIdx >= stringIdsSize) continue
                val descriptor = readString(bytes, leInt(bytes, stringIdsOff + descriptorIdx * 4))
                if (descriptor == null || descriptor.length < 3) continue
                if (descriptor[0] != 'L' || descriptor[descriptor.length - 1] != ';') continue
                val className = descriptor.substring(1, descriptor.length - 1).replace('/', '.')
                if (className.startsWith(prefix)) out.add(className)
            }
        }

        private fun leInt(bytes: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 3 >= bytes.size) return -1
            return (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        }

        /** Skips the uleb128 length prefix, then reads up to the NUL terminator. */
        private fun readString(bytes: ByteArray, offset: Int): String? {
            if (offset < 0 || offset >= bytes.size) return null
            var pos = offset
            while (pos < bytes.size && (bytes[pos].toInt() and 0x80) != 0) pos++
            if (pos >= bytes.size) return null
            pos++ // skip the length byte itself
            val start = pos
            while (pos < bytes.size && bytes[pos] != 0.toByte()) pos++
            if (pos >= bytes.size || pos <= start) return null
            return String(bytes, start, pos - start, Charsets.UTF_8)
        }
    }

    private companion object {
        const val CLS_BLUR_MANAGER = "com.oplus.systemui.notification.blur.ViewBlurManager"
        const val CLS_BLUR_MODE = "com.oplus.systemui.notification.row.material.NotificationBlurMode"
        const val CLS_PLATFORM_BLUR_MANAGER =
            "com.oplus.systemui.notification.blur.NotificationPlatFormBlurParamsManager"
        const val METHOD_REQUIRE_PROXY = "requireBlurProxyForView"
        const val METHOD_UPDATE_SEEDLINGS = "updateSeedlings"
        const val SUFFIX = "com.oplus.systemui."

        val HIGHLIGHT_GETTERS = setOf(
            "getGradientStrokeLineParams",
            "getInnerShadowParams",
            "getKeyguardStackingGradientStrokeLineParams",
            "getKeyguardStackingInnerShadowParams",
        )

        val APK_PATTERN = java.util.regex.Pattern.compile(
            "zip file \"([^\"]+\\.apk)\"|([^\\s\",\\[\\];:]+\\.apk)"
        )

        /** Standard install layout, in the order it is usually found. */
        val CANDIDATE_APKS = listOf(
            "/system_ext/app/SystemUI/SystemUI.apk",
            "/system/app/SystemUI/SystemUI.apk",
            "/system_ext/app/SystemUIPlugin/SystemUIPlugin.apk",
            "/system/app/SystemUIPlugin/SystemUIPlugin.apk",
        )
    }
}