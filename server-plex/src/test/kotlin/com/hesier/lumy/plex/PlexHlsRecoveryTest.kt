package com.hesier.lumy.plex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexHlsRecoveryTest {
    private val root = "https://plex.example/plex/video/:/transcode/universal/"
    private val start = "${root}start.m3u8?session=abc&offset=12"
    private val index = "${root}session/abc/base/index.m3u8"
    private val segment = "${root}session/abc/base/00005.ts"
    private val recovery = PlexHlsRecovery(start)

    @Test
    fun `a lost session needs both playlists before the segment can be read`() {
        val calls = mutableListOf<String>()
        assertFalse(recovery.recover(segment) { error("First miss") })
        assertTrue(recovery.recover(segment) {
            calls += it
            if (calls.size == 1) 404 else 200
        })
        assertEquals(listOf(index, start, index), calls)
        assertFalse(recovery.recover(segment) { error("Repeated repair") })
    }

    @Test
    fun `transient 404s and unrelated URLs do not trigger recovery`() {
        assertFalse(recovery.recover(segment) { error("First miss") })
        recovery.loaded()
        assertFalse(recovery.recover(segment) { error("Miss after success") })
        for (url in listOf(segment.replace("abc", "old"), segment.replace("plex.example", "elsewhere.example"), index)) {
            repeat(2) { assertFalse(recovery.recover(url) { error("Unrelated URL") }) }
        }
    }

    @Test
    fun `do not restart a healthy playlist or loop if renewal fails`() {
        for (status in listOf(200, 404)) {
            val calls = mutableListOf<String>()
            recovery.loaded()
            repeat(4) { assertFalse(recovery.recover(segment) { calls += it; status }) }
            assertEquals(if (status == 200) listOf(index) else listOf(index, start), calls)
        }
    }
}
