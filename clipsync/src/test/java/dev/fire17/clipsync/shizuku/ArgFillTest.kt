package dev.fire17.clipsync.shizuku

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake IClipboard shapes per API level; checks the by-type argument filling picks and fills right. */
class ArgFillTest {
    interface Listener

    class Api30 {
        var got: List<Any?>? = null
        fun addPrimaryClipChangedListener(l: Listener, pkg: String, userId: Int) { got = listOf(l, pkg, userId) }
        fun getPrimaryClip(pkg: String, userId: Int): String = "clip30:$pkg:$userId"
    }

    class Api33 {
        var got: List<Any?>? = null
        fun addPrimaryClipChangedListener(l: Listener, pkg: String, tag: String?, userId: Int) { got = listOf(l, pkg, tag, userId) }
        fun getPrimaryClip(pkg: String, tag: String?, userId: Int): String = "clip33:$pkg:$tag:$userId"
    }

    class Api35 {
        var got: List<Any?>? = null
        fun addPrimaryClipChangedListener(l: Listener, pkg: String, tag: String?, userId: Int, deviceId: Int) {
            got = listOf(l, pkg, tag, userId, deviceId)
        }
        fun getPrimaryClip(pkg: String, tag: String?, userId: Int, deviceId: Int): String = "clip35:$pkg:$tag:$userId:$deviceId"
    }

    class Throwing {
        fun getPrimaryClip(pkg: String, tag: String?, userId: Int, deviceId: Int): String =
            throw SecurityException("Calling uid 0 does not own package com.android.shell")
    }

    class Unfillable {
        fun getPrimaryClip(pkg: String, x: java.io.File): String = "never"
    }

    private val l = object : Listener {}
    private val pkg = ArgFill.SHELL_PKG

    @Test fun fillByTypeRules() {
        val types = arrayOf<Class<*>>(Listener::class.java, String::class.java, String::class.java,
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        assertArrayEquals(arrayOf<Any?>(l, pkg, null, 10, 0), ArgFill.fill(types, Listener::class.java, l, pkg, 10))
        assertNull(ArgFill.fill(arrayOf<Class<*>>(java.io.File::class.java), null, null, pkg, 0))
        assertNull("listener slot required", ArgFill.fill(arrayOf<Class<*>>(String::class.java), Listener::class.java, l, pkg, 0))
        assertArrayEquals(arrayOf<Any?>(false, 0L), ArgFill.fill(
            arrayOf<Class<*>>(Boolean::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!), null, null, pkg, 0))
    }

    @Test fun api30() {
        val c = Api30()
        assertTrue(ArgFill.invokeBest(c, "addPrimaryClipChangedListener", Listener::class.java, l, pkg, 0).ok)
        assertEquals(listOf<Any?>(l, pkg, 0), c.got)
        assertEquals("clip30:$pkg:0", ArgFill.invokeBest(c, "getPrimaryClip", null, null, pkg, 0).value)
    }

    @Test fun api33() {
        val c = Api33()
        assertTrue(ArgFill.invokeBest(c, "addPrimaryClipChangedListener", Listener::class.java, l, pkg, 0).ok)
        assertEquals(listOf<Any?>(l, pkg, null, 0), c.got)
        assertEquals("clip33:$pkg:null:0", ArgFill.invokeBest(c, "getPrimaryClip", null, null, pkg, 0).value)
    }

    @Test fun api35WithUserId() {
        val c = Api35()
        val r = ArgFill.invokeBest(c, "addPrimaryClipChangedListener", Listener::class.java, l, pkg, 0)
        assertTrue(r.ok)
        assertEquals("addPrimaryClipChangedListener(Listener,String,String,int,int)", r.signature)
        assertEquals(listOf<Any?>(l, pkg, null, 0, 0), c.got)
        assertEquals("clip35:$pkg:null:10:0", ArgFill.invokeBest(c, "getPrimaryClip", null, null, pkg, 10).value)
    }

    @Test fun errorsAreReportedNotHidden() {
        val r = ArgFill.invokeBest(Throwing(), "getPrimaryClip", null, null, pkg, 0)
        assertFalse(r.ok)
        assertTrue(r.error!!.contains("SecurityException"))
        assertTrue(r.error!!.contains("does not own package"))
        assertFalse(ArgFill.invokeBest(Unfillable(), "getPrimaryClip", null, null, pkg, 0).ok)
        assertFalse(ArgFill.invokeBest(Api30(), "noSuchMethod", null, null, pkg, 0).ok)
    }
}
