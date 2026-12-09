package com.wangzan101.mika.core.safety.guard

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class PhoneUiFuseTest {
    @Test fun tripsExactlyAtTheThirdContiguousUnchangedAction() {
        val fuse = PhoneUiFuse()
        assertFalse(fuse.action(7L to 7L))
        assertFalse(fuse.action(7L to 7L))
        assertTrue(fuse.action(7L to 7L))
        assertTrue(fuse.tripped)
        assertFalse(fuse.action(8L to 8L))
        assertTrue(fuse.tripped)
        fuse.reset()
        assertFalse(fuse.tripped)
        assertFalse(fuse.action(7L to 7L))
    }

    @Test fun breaksOnChangesUnknownStatesAndDifferentPages() {
        val fuse = PhoneUiFuse()
        repeat(2) { assertFalse(fuse.action(7L to 7L)) }
        assertFalse(fuse.action(7L to 8L))
        repeat(2) { assertFalse(fuse.action(8L to 8L)) }
        assertFalse(fuse.action(null))
        repeat(2) { assertFalse(fuse.action(8L to 8L)) }
        repeat(2) { assertFalse(fuse.action(9L to 9L)) }
        assertTrue(fuse.action(9L to 9L))
    }
}
