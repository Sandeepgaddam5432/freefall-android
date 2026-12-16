package dev.freefall.mobile.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {
    private val json = """
    {"object":"list","data":[
      {"id":"acme/text-small-1","created":1700000000,"owned_by":"acme"},
      {"id":"acme/vision-2","created":1710000000,"architecture":{"input_modalities":["text","image"],"output_modalities":["text"]}},
      {"id":"acme/vision-3","created":1720000000,"capabilities":{"vision":true}},
      {"id":"acme/text-4","created":1730000000,"capabilities":{"vision":false}},
      {"id":"acme/embed-9","created":1740000000},
      {"id":"acme/whisper-large","created":1750000000},
      {"id":"acme/gpt-4o-mini","created":1705000000}
    ]}"""

    @Test fun parsesMetadataVisionAndFiltersNonChat() {
        val models = ModelCatalog.parse(json)
        assertEquals(7, models.size)
        assertFalse(models.first { it.id == "acme/embed-9" }.chatCapable)
        assertFalse(models.first { it.id == "acme/whisper-large" }.chatCapable)
        val v2 = models.first { it.id == "acme/vision-2" }
        assertTrue(v2.vision); assertEquals(VisionSource.METADATA, v2.visionSource)
        assertTrue(models.first { it.id == "acme/vision-3" }.vision)
        assertFalse(models.first { it.id == "acme/text-4" }.vision)
        val heur = models.first { it.id == "acme/gpt-4o-mini" }
        assertTrue(heur.vision); assertEquals(VisionSource.NAME_HEURISTIC, heur.visionSource)
    }

    @Test fun latestPrefersNewestVisionModel() {
        val models = ModelCatalog.parse(json)
        // text-4 is newer overall but cannot see images: the screen agent needs vision.
        assertEquals("acme/vision-3", ModelCatalog.pickLatest(models)!!.id)
        assertEquals("acme/text-4", ModelCatalog.pickLatest(models, preferVision = false)!!.id)
        assertEquals("acme/vision-3", ModelCatalog.sortedLatestFirst(models.filter { it.chatCapable }).first { it.vision }.id)
    }

    @Test fun fallsBackToLatestTextModelWhenNoVision() {
        val m = ModelCatalog.parse("""{"data":[{"id":"a-1","created":1},{"id":"a-2","created":2}]}""")
        assertEquals("a-2", ModelCatalog.pickLatest(m)!!.id)
    }

    @Test fun usesVersionNumbersWhenNoDatesAreReported() {
        val m = ModelCatalog.parse("""{"data":[{"id":"zeta-3.5"},{"id":"zeta-4"},{"id":"zeta-3.10"}]}""")
        assertEquals("zeta-4", ModelCatalog.pickLatest(m)!!.id)
        val m2 = ModelCatalog.parse("""{"data":[{"id":"zeta-3.5"},{"id":"zeta-3.10"}]}""")
        assertEquals("zeta-3.10", ModelCatalog.pickLatest(m2)!!.id)
    }

    @Test fun acceptsIsoDatesBareArraysAndStrings() {
        val m = ModelCatalog.parse("""[{"id":"x","release_date":"2025-03-01"},{"id":"y","created_at":"2025-06-01T00:00:00Z"},"z"]""")
        assertEquals(3, m.size)
        assertNotNull(m.first { it.id == "x" }.created)
        assertEquals("y", ModelCatalog.pickLatest(m)!!.id)
    }
}

