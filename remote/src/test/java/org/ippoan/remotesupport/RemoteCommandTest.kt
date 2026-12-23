package org.ippoan.remotesupport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteCommandTest {
    private fun pointer(body: String) = RemoteCommand.parse("""{"type":"pointer","pointer":$body}""")

    @Test
    fun touch() {
        assertEquals(
            RemoteCommand.Touch(RemoteCommand.Finger.DOWN, 0.5f, 0.25f), pointer("""{"t":"touch","a":0,"x":0.5,"y":0.25}""")
        )
        assertEquals(RemoteCommand.Touch(RemoteCommand.Finger.UP, 0f, 1f), pointer("""{"t":"touch","a":1,"x":0,"y":1}"""))
        assertEquals(RemoteCommand.Touch(RemoteCommand.Finger.MOVE, 1f, 0f), pointer("""{"t":"touch","a":2,"x":1,"y":0}"""))
    }

    @Test
    fun wheelAndButton() {
        assertEquals(RemoteCommand.Wheel(0.5f, 0.5f, true), pointer("""{"t":"wheel","x":0.5,"y":0.5,"d":1}"""))
        assertEquals(RemoteCommand.Wheel(0.5f, 0.5f, false), pointer("""{"t":"wheel","x":0.5,"y":0.5,"d":-1}"""))
        assertEquals(RemoteCommand.Button("back"), pointer("""{"t":"button","id":"back"}"""))
    }

    @Test
    fun typeTakesOnlyTheTypeInput() {
        val typed = pointer("""{"t":"input","id":"type","text":"","secret":"abc"}""") as RemoteCommand.Type
        assertEquals("abc", typed.text)
        assertNull(pointer("""{"t":"input","id":"wifi","text":"name","secret":"abc"}"""))
        assertNull(pointer("""{"t":"input","id":"type","text":"","secret":""}"""))
        assertNull(pointer("""{"t":"input","id":"type","text":"","secret":"${"a".repeat(RemoteCommand.TEXT_MAX + 1)}"}"""))
    }

    @Test
    fun rejectsBrokenMessages() {
        assertNull(RemoteCommand.parse("not json"))
        assertNull(RemoteCommand.parse("""{"type":"text","text":"hello"}"""))
        assertNull(RemoteCommand.parse("""{"type":"pointer"}"""))
        assertNull(pointer("""{"t":"touch","a":3,"x":0.5,"y":0.5}"""))
        assertNull(pointer("""{"t":"touch","a":0,"x":1.5,"y":0.5}"""))
        assertNull(pointer("""{"t":"touch","a":0,"x":0.5}"""))
        assertNull(pointer("""{"t":"move","x":0.5,"y":0.5}"""))
    }
}
