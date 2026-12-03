package io.legado.app.feature.readaloud.mimo

import androidx.navigation3.runtime.NavKey
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorStatus
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignCandidate
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.help.readaloud.mimo.MimoKeyKind
import io.legado.app.help.readaloud.mimo.MimoProtocolHelper
import io.legado.app.help.readaloud.mimo.MimoTransportMode
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import io.legado.app.ui.main.MainNavigator
import io.legado.app.ui.main.MainRouteBookVoiceCasting
import io.legado.app.ui.main.MainRouteCloudTtsEngines
import io.legado.app.ui.main.MainRouteHome
import io.legado.app.ui.main.MainRouteMimoVoiceStudio
import io.legado.app.ui.main.MainRouteReadBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MimoEngineEditorAndStudioTest {

    @Test
    fun `detects token plan route for tp and ttp prefixes`() {
        val tpSummary = describeMimoRoute(
            apiKey = "tp-fake-unit-test-token-1234",
            baseUrl = "",
            options = MimoTtsOptions(),
        )
        assertEquals("Token Plan", tpSummary.routeBadge)
        assertTrue(tpSummary.routeSummary.contains("token-plan-cn.xiaomimimo.com/v1"))
        assertNull(tpSummary.errorMessage)

        val ttpSummary = describeMimoRoute(
            apiKey = "ttp-fake-unit-test-token-5678",
            baseUrl = "",
            options = MimoTtsOptions(),
        )
        assertEquals("Token Plan", ttpSummary.routeBadge)
        assertTrue(ttpSummary.routeSummary.contains("token-plan-cn.xiaomimimo.com/v1"))
        assertNull(ttpSummary.errorMessage)
    }

    @Test
    fun `detects payg route for sk prefix`() {
        val summary = describeMimoRoute(
            apiKey = "sk-fake-unit-test-key-9999",
            baseUrl = "",
            options = MimoTtsOptions(),
        )
        assertEquals("按量计费", summary.routeBadge)
        assertTrue(summary.routeSummary.contains("api.xiaomimimo.com/v1"))
        assertNull(summary.errorMessage)
    }

    @Test
    fun `auto corrects mismatched official host with warning when keyKind is AUTO`() {
        val summary = describeMimoRoute(
            apiKey = "tp-fake-unit-test-token-0000",
            baseUrl = MimoProtocolHelper.PAYG_BASE_URL,
            options = MimoTtsOptions(keyKind = MimoKeyKind.AUTO.storageValue),
        )
        assertTrue(summary.routeSummary.contains("token-plan-cn.xiaomimimo.com/v1"))
        assertNotNull(summary.warningMessage)
        assertNull(summary.errorMessage)
    }

    @Test
    fun `reports error for insecure non-loopback http base url`() {
        val summary = describeMimoRoute(
            apiKey = "sk-fake-unit-test-key-0000",
            baseUrl = "http://example.com/v1",
            options = MimoTtsOptions(),
        )
        assertNotNull(summary.errorMessage)
    }

    @Test
    fun `options json round-trips transport mode timeout and boolean switches`() {
        var json = "{}"

        // Default Wi-Fi-only switch is ON (allowCellularVoiceClone == false)
        val initial = MimoTtsOptions.parse(json)
        assertFalse(initial.allowCellularVoiceClone)
        assertTrue(initial.fallbackToSystemTts)
        assertTrue(initial.directorModeEnabled)
        assertTrue(initial.autoVoiceDesignEnabled)
        assertEquals(9_000L, initial.attemptTimeoutMs)
        assertEquals(MimoTransportMode.MP3, initial.resolvedTransportMode)

        // Toggle transport mode to hybrid and set timeout to 15s
        json = updateMimoOptionsJson(json) {
            it.copy(
                transportMode = MimoTransportMode.HYBRID_FIRST_STREAM_PCM.storageValue,
                attemptTimeoutMs = 15_000L,
                allowCellularVoiceClone = true,
                fallbackToSystemTts = false,
                directorModeEnabled = false,
                autoVoiceDesignEnabled = false,
            )
        }
        val parsed = MimoTtsOptions.parse(json)
        assertEquals(MimoTransportMode.HYBRID_FIRST_STREAM_PCM, parsed.resolvedTransportMode)
        assertEquals(15_000L, parsed.attemptTimeoutMs)
        assertTrue(parsed.allowCellularVoiceClone)
        assertFalse(parsed.fallbackToSystemTts)
        assertFalse(parsed.directorModeEnabled)
        assertFalse(parsed.autoVoiceDesignEnabled)

        // Out-of-range timeout is clamped to 4s..25s
        val clampedLow = MimoTtsOptions.parse(
            updateMimoOptionsJson(json) { it.copy(attemptTimeoutMs = 1_000L) }
        )
        assertEquals(4_000L, clampedLow.attemptTimeoutMs)

        val clampedHigh = MimoTtsOptions.parse(
            updateMimoOptionsJson(json) { it.copy(attemptTimeoutMs = 99_000L) }
        )
        assertEquals(25_000L, clampedHigh.attemptTimeoutMs)
    }

    @Test
    fun `formats candidate duration and size metrics clearly`() {
        assertEquals("4.6s · 27.9 KB · MP3", formatCandidateMetrics(4_560L, 28_570L))
        assertEquals("未知时长 · 0 KB · MP3", formatCandidateMetrics(0L, 0L))
    }

    @Test
    fun `filters director status strictly by current bookUrl`() {
        val statusForOther = MimoDirectorStatus.AnalyzingChapter("book-b", 2, "第二章")
        assertEquals(
            MimoDirectorStatus.Idle,
            MimoVoiceStudioViewModel.filterStatusForBook(statusForOther, "book-a"),
        )
        val statusForSelf = MimoDirectorStatus.Ready("book-a", 3, annotationCount = 24)
        assertEquals(
            statusForSelf,
            MimoVoiceStudioViewModel.filterStatusForBook(statusForSelf, "book-a"),
        )
    }

    @Test
    fun `maps role record and ranks locked roles ahead of candidates and preset roles`() {
        assertTrue(
            MimoVoiceStudioViewModel.statusSortRank(VoiceDesignStatus.LOCKED) <
                MimoVoiceStudioViewModel.statusSortRank(VoiceDesignStatus.CANDIDATES_READY)
        )
        assertTrue(
            MimoVoiceStudioViewModel.statusSortRank(VoiceDesignStatus.CANDIDATES_READY) <
                MimoVoiceStudioViewModel.statusSortRank(VoiceDesignStatus.FALLBACK_PRESET)
        )

        val record = CharacterVoiceDesignRecord(
            bookUrl = "book-a",
            characterKey = "lin_mo",
            characterName = "林墨",
            aliases = listOf("墨哥", "小林"),
            gender = "男",
            age = "青年",
            isExtra = false,
            dialogueCount = 18,
            voiceDesignPrompt = "清冷克制的青年男声，共鸣沉稳。",
            status = VoiceDesignStatus.LOCKED,
            candidates = listOf(
                VoiceDesignCandidate("cand-1", "/tmp/c1.mp3", 4_500L, 28_000L),
                VoiceDesignCandidate("cand-2", "/tmp/c2.mp3", 5_100L, 30_000L),
            ),
            lockedSamplePath = "/tmp/locked.mp3",
            lockedVoiceId = "voice-locked-1",
            userLocked = true,
        )
        val ui = MimoVoiceStudioViewModel.toRoleCardUi(
            record = record,
            availableVoiceIds = setOf("voice-locked-1"),
            lockedCandidateId = "cand-2",
        )
        assertEquals("林墨", ui.characterName)
        assertEquals("voice-locked-1", ui.lockedVoiceId)
        assertFalse(ui.candidates[0].isLockedSample)
        assertTrue(ui.candidates[1].isLockedSample)
    }

    @Test
    fun `navigator pushes mimo voice studio over casting and allows opening cloud tts`() {
        val reader = MainRouteReadBook(bookUrl = "book-1")
        val casting = MainRouteBookVoiceCasting(bookUrl = "book-1")
        val studio = MainRouteMimoVoiceStudio(bookUrl = "book-1")
        val cloudTts = MainRouteCloudTtsEngines(bookUrl = "book-1")

        val backStack = mutableListOf<NavKey>(MainRouteHome, reader, casting)
        MainNavigator.navigateToRoute(backStack, studio)
        assertEquals(listOf(MainRouteHome, reader, casting, studio), backStack)

        MainNavigator.navigateToRoute(backStack, cloudTts)
        assertEquals(listOf(MainRouteHome, reader, casting, studio, cloudTts), backStack)
    }
}
