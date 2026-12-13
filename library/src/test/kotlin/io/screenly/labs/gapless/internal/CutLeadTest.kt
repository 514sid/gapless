package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessAsset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CutLeadTest {
    private val image = GaplessAsset.Image("i", "photo.jpg")
    private val video = GaplessAsset.Video(id = "v", uri = "file:///v.mp4", mimeType = "video/mp4")
    private val imageItem = PlaybackItem.Image(model = "photo.jpg")

    @Test
    fun `the first measure is taken as it is, later ones move it by a third`() {
        val lead = CutLead()
        assertEquals(0L, lead.leadMs(image))
        lead.learn(imageItem, 30L)
        assertEquals(30L, lead.leadMs(image))
        lead.learn(imageItem, 0L)
        assertEquals(20L, lead.leadMs(image))
    }

    @Test
    fun `video is never led and teaches nothing`() {
        val lead = CutLead()
        lead.learn(PlaybackItem.Video(uri = "file:///v.mp4"), 90L)
        assertEquals(0L, lead.leadMs(image))
        lead.learn(imageItem, 20L)
        assertEquals(0L, lead.leadMs(video))
    }

    @Test
    fun `a latency below zero or past the limit is ignored`() {
        val lead = CutLead()
        lead.learn(imageItem, 25L)
        lead.learn(imageItem, -5L)
        lead.learn(imageItem, CutLead.MAX_LEAD_MS + 1)
        assertEquals(25L, lead.leadMs(image))
    }
}
