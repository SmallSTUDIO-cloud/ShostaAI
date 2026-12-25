package ai.shosta.app.voice

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regression test for the startup crash fixed in December 2026:
 *
 *   private val _state = MutableStateFlow(snapshot())
 *
 * called snapshot() during construction; snapshot()'s defaulted `status`
 * argument read `_state.value`, which was still null at that point. The first
 * composition of MainScreen touches the lazy VoiceController, so the app
 * crashed on launch with an NPE inside `VoiceController.<init>`.
 *
 * The test emulates that exact path on the JVM: construct a real
 * [VoiceController] from a real (Robolectric) Application and read its
 * initial [VoiceController.state] — the sequence MainScreen performs.
 * sdk=34: the newest Android API Robolectric 4.18.1 emulates on JDK 17.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceControllerInitializationTest {

    private fun freshScope() = CoroutineScope(Dispatchers.Unconfined)

    private fun application(): Application = RuntimeEnvironment.getApplication()

    private fun clearVoicePrefs() {
        application()
            .getSharedPreferences("shosta_settings", Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    @Test
    fun constructionPublishesInitialIdleState() {
        clearVoicePrefs()
        // This is the exact call chain that crashed: first composition of
        // MainScreen reads the lazy voiceController and its state flow.
        val scope = freshScope()
        val controller = VoiceController(application(), scope)

        val initial = controller.state.value
        assertEquals(VoiceController.Status.IDLE, initial.status)
        assertEquals(VoicePacks.LANG_BN, initial.language)
        assertFalse(initial.speakReplies)
        assertFalse(initial.packsInstalled)
        assertNull(initial.message)
        assertNull(controller.transcript.value)
        assertEquals(VoiceInstallState.Idle, controller.installState.value)

        controller.release()
        scope.cancel()
    }

    @Test
    fun postInitPublishReflectsSettingsChanges() {
        clearVoicePrefs()
        val scope = freshScope()
        val controller = VoiceController(application(), scope)

        controller.setSpeakReplies(true)
        assertTrue(controller.state.value.speakReplies)
        controller.setSpeakReplies(false)
        assertFalse(controller.state.value.speakReplies)

        controller.refresh() // must not throw and must keep a valid state
        assertEquals(VoiceController.Status.IDLE, controller.state.value.status)
        controller.clearError() // no sticky error: stays IDLE
        assertEquals(VoiceController.Status.IDLE, controller.state.value.status)

        controller.release()
        scope.cancel()
    }

    @Test
    fun languageIsNormalizedToBnOrEn() {
        clearVoicePrefs()
        val scope = freshScope()
        val controller = VoiceController(application(), scope)

        controller.setLanguage("EN")
        assertEquals(VoicePacks.LANG_EN, controller.state.value.language)
        controller.setLanguage("bogus")
        assertEquals(VoicePacks.LANG_BN, controller.state.value.language)
        controller.setLanguage("bn")
        assertEquals(VoicePacks.LANG_BN, controller.state.value.language)

        controller.release()
        scope.cancel()
    }
}
