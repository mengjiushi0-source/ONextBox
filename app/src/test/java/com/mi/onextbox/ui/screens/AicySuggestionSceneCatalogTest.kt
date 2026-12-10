package com.mi.onextbox.ui.screens

import com.mi.onextbox.lsp.AicySuggestionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Keeps the UI scene table and the preference key list from drifting apart. */
class AicySuggestionSceneCatalogTest {
    @Test fun scenesMatchPreferenceKeysInOrder() {
        assertEquals(AicySuggestionSettings.sceneKeys, aicyScenes.map { it.key })
    }

    @Test fun capabilitiesAreUnique() {
        assertEquals(aicyScenes.size, aicyScenes.map { it.capability }.toSet().size)
    }

    @Test fun everySceneCarriesTitleAndSummary() {
        aicyScenes.forEach { scene ->
            assertNotEquals("missing title for ${scene.key}", 0, scene.title)
            assertNotEquals("missing summary for ${scene.key}", 0, scene.summary)
        }
    }

    @Test fun sceneKeysStayInsideTheSettingsKeySet() {
        aicyScenes.forEach { scene ->
            assertEquals("${scene.key} is not mirrored by the settings object",
                true, scene.key in AicySuggestionSettings.keys)
        }
    }
}
