package com.slamzy.portal.node.daemon

import android.annotation.SuppressLint
import java.lang.reflect.Method

/**
 * In-process hidden API exemption helper for `uid=0` `SlamzyDaemonMain`.
 *
 * Uses `VMRuntime.setHiddenApiExemptions("L")` via direct reflection, meta-reflection,
 * or `sun.misc.Unsafe` without mutating any global `hidden_api_policy` system settings.
 */
object HiddenApiBypass {

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun bypass(): Boolean {
        if (tryDirectVmRuntimeExemption()) {
            return true
        }
        if (tryMetaReflectionExemption()) {
            return true
        }
        if (tryUnsafeExemption()) {
            return true
        }
        return false
    }

    @SuppressLint("PrivateApi")
    private fun tryDirectVmRuntimeExemption(): Boolean {
        return runCatching {
            val vmRuntimeClass = Class.forName("dalvik.system.VMRuntime")
            val getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime")
            getRuntime.isAccessible = true
            val runtime = getRuntime.invoke(null)
            val setExemptions = vmRuntimeClass.getDeclaredMethod(
                "setHiddenApiExemptions",
                Array<String>::class.java
            )
            setExemptions.isAccessible = true
            setExemptions.invoke(runtime, arrayOf("L"))
            true
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun tryMetaReflectionExemption(): Boolean {
        return runCatching {
            val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
            val getDeclaredMethod = Class::class.java.getDeclaredMethod(
                "getDeclaredMethod",
                String::class.java,
                emptyArray<Class<*>>().javaClass
            )
            val vmRuntimeClass = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
            val getRuntime = getDeclaredMethod.invoke(
                vmRuntimeClass,
                "getRuntime",
                emptyArray<Class<*>>()
            ) as Method
            val setExemptions = getDeclaredMethod.invoke(
                vmRuntimeClass,
                "setHiddenApiExemptions",
                arrayOf(Array<String>::class.java)
            ) as Method

            getRuntime.isAccessible = true
            setExemptions.isAccessible = true
            val runtime = getRuntime.invoke(null)
            setExemptions.invoke(runtime, arrayOf("L"))
            true
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun tryUnsafeExemption(): Boolean {
        return runCatching {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val theUnsafeField = unsafeClass.getDeclaredField("theUnsafe")
            theUnsafeField.isAccessible = true
            val unsafe = theUnsafeField.get(null)

            val objectFieldOffset = unsafeClass.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java)
            val putBoolean = unsafeClass.getMethod(
                "putBoolean",
                Any::class.java,
                Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType
            )

            // Mark AccessibleObject.override = true directly via Unsafe
            val overrideField = java.lang.reflect.AccessibleObject::class.java.getDeclaredField("override")
            val overrideOffset = objectFieldOffset.invoke(unsafe, overrideField) as Long

            val vmRuntimeClass = Class.forName("dalvik.system.VMRuntime")
            val getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime")
            putBoolean.invoke(unsafe, getRuntime, overrideOffset, true)
            val runtime = getRuntime.invoke(null)

            val setExemptions = vmRuntimeClass.getDeclaredMethod(
                "setHiddenApiExemptions",
                Array<String>::class.java
            )
            putBoolean.invoke(unsafe, setExemptions, overrideOffset, true)
            setExemptions.invoke(runtime, arrayOf("L"))
            true
        }.getOrDefault(false)
    }
}
