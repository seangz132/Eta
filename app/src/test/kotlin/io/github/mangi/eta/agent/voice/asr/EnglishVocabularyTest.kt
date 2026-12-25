package io.github.mangi.eta.agent.voice.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class EnglishVocabularyTest {
    @Test fun normalizesCommonAppNamesAndAliases() {
        assertEquals("open Gmail and Google Maps", EnglishVocabulary.normalize("open g mail and google maps"))
        assertEquals("turn on Wi-Fi", EnglishVocabulary.normalize("turn on wifi"))
        assertEquals("message on WhatsApp", EnglishVocabulary.normalize("message on whats app"))
    }

    @Test fun customTermsAreApplied() {
        assertEquals(
            "open Pixel Studio",
            EnglishVocabulary.normalize("open pixel studio", listOf("Pixel Studio")),
        )
    }
}
