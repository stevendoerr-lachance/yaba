package dev.steven.s3control.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sheets' stack ([SheetStack]) under [SheetHost]: the last opened is on top and the one drawn, back takes the top
 * off, a lower sheet can close under the top one, and a caller that registers again keeps its place.
 */
class SheetStackTest {
    @Test
    fun emptyStackHasNoTop() {
        val s = SheetStack<String>()
        assertTrue(s.isEmpty)
        assertNull(s.top)
        assertNull(s.topKey)
        assertNull(s.pop())
    }

    @Test
    fun pushPutsOnTop() {
        val s = SheetStack<String>()
        s.push("a", "Archiv")
        s.push("b", "Tonwahl")
        assertEquals(2, s.size)
        assertEquals("Tonwahl", s.top)
        assertEquals("b", s.topKey)
        assertEquals(listOf("Archiv", "Tonwahl"), s.items)
    }

    @Test
    fun popTakesTheTopAndTheOneBelowWins() {
        val s = SheetStack<String>()
        s.push("a", "Platz wählen")
        s.push("b", "Tonwahl")
        assertEquals("Tonwahl", s.pop())
        assertEquals("Platz wählen", s.top)
        assertEquals("Platz wählen", s.pop())
        assertTrue(s.isEmpty)
    }

    @Test
    fun aLowerSheetClosesUnderTheTop() {
        val s = SheetStack<String>()
        s.push("a", "A")
        s.push("b", "B")
        s.push("c", "C")
        assertEquals("B", s.remove("b"))
        assertEquals("C", s.top)
        assertEquals(listOf("A", "C"), s.items)
        // and when the top goes, the lowest is next
        s.pop()
        assertEquals("A", s.top)
    }

    @Test
    fun removingAnUnknownKeyChangesNothing() {
        val s = SheetStack<String>()
        s.push("a", "A")
        assertNull(s.remove("x"))
        assertEquals(listOf("A"), s.items)
    }

    @Test
    fun theSameKeyAgainKeepsItsPlace() {
        val s = SheetStack<String>()
        s.push("a", "A1")
        s.push("b", "B")
        s.push("a", "A2")
        assertEquals("B", s.top)
        assertEquals(listOf("A2", "B"), s.items)
    }

    @Test
    fun hostDismissesTheTopAndClosesOnlyItsOwnEntry() {
        val host = SheetHost()
        assertFalse(host.hasSheets)
        assertFalse(host.dismissTop())
        val dismissed = mutableListOf<String>()
        fun entry(key: String) = SheetEntry(
            key,
            mutableStateOf(SheetSpec(key, { dismissed += key }, Modifier, null, {}, null, LazyListState(), {})),
        )
        val a = entry("a")
        val b = entry("b")
        host.open(a)
        host.open(b)
        assertTrue(host.hasSheets)
        // Back asks the top sheet's caller; the caller stops composing it, and its entry closes.
        assertTrue(host.dismissTop())
        assertEquals(listOf("b"), dismissed)
        host.close(b)
        assertTrue(host.dismissTop())
        assertEquals(listOf("b", "a"), dismissed)
        // A recreated caller opens under the same key; the old entry's late close must not take the new one off.
        val again = entry("a")
        host.open(again)
        host.close(a)
        assertTrue(host.hasSheets)
        host.close(again)
        assertFalse(host.hasSheets)
    }
}
