package dev.fire17.clipsync.shizuku

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Calls a hidden IClipboard method whose parameter list changed across API levels, by FILLING
 * ARGUMENTS BY TYPE instead of hard-coding one signature. Known shapes (AOSP):
 *
 *   API 30      addPrimaryClipChangedListener(listener, String pkg, int userId)
 *               getPrimaryClip(String pkg, int userId)
 *   API 31-33   addPrimaryClipChangedListener(listener, String pkg, String attributionTag, int userId)
 *               getPrimaryClip(String pkg, String attributionTag, int userId)
 *   API 34+     addPrimaryClipChangedListener(listener, String pkg, String attributionTag, int userId, int deviceId)
 *               getPrimaryClip(String pkg, String attributionTag, int userId, int deviceId)
 *
 * Rule: the listener goes in the listener-typed slot; the FIRST String is the calling package
 * ("com.android.shell" — it must belong to uid 2000), later Strings are null (attribution tag);
 * the FIRST int is the user id, later ints are 0 (DEVICE_ID_DEFAULT); booleans false, longs 0.
 * A parameter of any other type makes the overload unusable. Overloads are tried longest-first.
 *
 * Independent reimplementation of the "fill by type" idea (no code copied from GPL sources).
 * Pure JVM, unit-tested with fake signatures.
 */
object ArgFill {
    const val SHELL_PKG = "com.android.shell"

    /** Arguments for one overload, or null if a parameter type cannot be filled. */
    fun fill(types: Array<Class<*>>, listenerType: Class<*>?, listener: Any?, pkg: String, userId: Int): Array<Any?>? {
        var strings = 0
        var ints = 0
        val out = arrayOfNulls<Any?>(types.size)
        for ((i, t) in types.withIndex()) {
            out[i] = when {
                listenerType != null && t == listenerType -> listener
                t == String::class.java -> if (strings++ == 0) pkg else null
                t == Int::class.javaPrimitiveType || t == Int::class.javaObjectType ->
                    if (ints++ == 0) userId else 0
                t == Boolean::class.javaPrimitiveType || t == Boolean::class.javaObjectType -> false
                t == Long::class.javaPrimitiveType || t == Long::class.javaObjectType -> 0L
                else -> return null
            }
        }
        // The listener must actually have been placed if the caller supplied one.
        if (listenerType != null && types.none { it == listenerType }) return null
        return out
    }

    /** Candidate overloads of [name] on [target], longest parameter list first. */
    fun candidates(target: Any, name: String): List<Method> =
        target.javaClass.methods.filter { it.name == name }.sortedByDescending { it.parameterTypes.size }

    class Outcome(val ok: Boolean, val value: Any?, val error: String?, val signature: String?)

    /** Try each overload until one returns. A thrown SecurityException etc. is reported, not hidden. */
    fun invokeBest(target: Any, name: String, listenerType: Class<*>?, listener: Any?, pkg: String, userId: Int): Outcome {
        var lastErr: String? = "no method $name"
        for (m in candidates(target, name)) {
            val args = fill(m.parameterTypes, listenerType, listener, pkg, userId) ?: continue
            val sig = m.parameterTypes.joinToString(",", "$name(", ")") { it.simpleName }
            try {
                return Outcome(true, m.invoke(target, *args), null, sig)
            } catch (e: InvocationTargetException) {
                val c = e.targetException ?: e
                lastErr = "$sig -> ${c.javaClass.simpleName}: ${c.message?.take(160)}"
            } catch (t: Throwable) {
                lastErr = "$sig -> ${t.javaClass.simpleName}: ${t.message?.take(160)}"
            }
        }
        return Outcome(false, null, lastErr, null)
    }
}
