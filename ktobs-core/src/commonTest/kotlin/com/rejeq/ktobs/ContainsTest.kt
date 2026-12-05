package com.rejeq.ktobs

import com.rejeq.ktobs.model.SourceCapabilities
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContainsTest {
    @Test
    fun testEventSubs() {
        val both = ObsEventSubs.General + ObsEventSubs.Inputs

        assertTrue(both.contains(ObsEventSubs.General))
        assertTrue((both + ObsEventSubs.Config).contains(both))
        assertFalse(ObsEventSubs.General.contains(both))
        assertFalse(both.contains(ObsEventSubs.General + ObsEventSubs.Config))
        assertFalse(ObsEventSubs.General.contains(ObsEventSubs.Config))

        assertTrue(ObsEventSubs.None.contains(ObsEventSubs.None))
        assertFalse(ObsEventSubs.All.contains(ObsEventSubs.None))
        assertFalse(ObsEventSubs.General.contains(ObsEventSubs.None))
    }

    @Test
    fun testSourceCapabilities() {
        val both = SourceCapabilities.Video + SourceCapabilities.Audio

        assertTrue(both.contains(SourceCapabilities.Video))
        assertTrue((both + SourceCapabilities.Async).contains(both))
        assertFalse(SourceCapabilities.Video.contains(both))
        assertFalse(
            both.contains(SourceCapabilities.Video + SourceCapabilities.Async),
        )
        assertFalse(SourceCapabilities.Video.contains(SourceCapabilities.Audio))
    }
}
