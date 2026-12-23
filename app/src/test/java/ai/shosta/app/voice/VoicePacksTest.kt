package ai.shosta.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePacksTest {

    @Test
    fun allPacksAreHttpsAndPinExactSizes() {
        VoicePacks.ALL.forEach { pack ->
            assertTrue("${pack.id} must download over https", pack.url.startsWith("https://"))
            assertTrue("${pack.id} url must be a GitHub release asset", pack.url.contains("github.com/"))
            assertTrue("${pack.id} archive size must be plausible", pack.archiveBytes > 5_000_000L)
            val okSuffix = if (pack.rawFileName != null) pack.url.endsWith(".txt") else pack.url.endsWith(".tar.bz2")
            assertTrue("${pack.id} url must point at a tar.bz2 (or .txt for raw files)", okSuffix)
        }
    }

    @Test
    fun packIdsAndInstallDirsAreUnique() {
        assertEquals(VoicePacks.ALL.size, VoicePacks.ALL.map { it.id }.toSet().size)
        assertEquals(VoicePacks.ALL.size, VoicePacks.ALL.map { it.installDirName }.toSet().size)
    }

    @Test
    fun totalBytesSumsToTheDocumentedConstant() {
        assertEquals(350_626_479L, VoicePacks.TOTAL_BYTES)
        assertEquals(VoicePacks.TOTAL_BYTES, VoicePacks.ALL.sumOf { it.archiveBytes })
    }

    @Test
    fun languageSubsetsCarryExactlyWhatTheVoiceNeeds() {
        val bn = VoicePacks.forLanguage("bn")
        val en = VoicePacks.forLanguage("en")
        assertTrue(bn.any { it.id == VoicePacks.BN_STT.id })
        assertTrue(bn.any { it.id == VoicePacks.BN_TTS.id })
        assertTrue(en.any { it.id == VoicePacks.EN_STT.id })
        assertTrue(en.any { it.id == VoicePacks.EN_TTS.id })
        // the shared en-US lexicon is required by the English Piper voice
        assertTrue(en.any { it.id == VoicePacks.LEXICON_EN.id })
        assertTrue(bn.none { it.id == VoicePacks.LEXICON_EN.id })
        assertTrue(bn.none { it.id.startsWith("stt-en") || it.id.startsWith("tts-en") })
        assertTrue(en.none { it.id.startsWith("stt-bn") || it.id.startsWith("tts-bn") })
    }

    @Test
    fun everyPackDeclaresSaneExtractionMinimums() {
        VoicePacks.ALL.forEach { pack ->
            if (pack.rawFileName == null) {
                assertTrue("${pack.id} minFiles", pack.minFiles >= 2)
            }
            if (pack.kind == VoicePackKind.LEXICON) {
                assertTrue("${pack.id} raw-file pack must name its file", !pack.rawFileName.isNullOrBlank())
                assertTrue("${pack.id} raw-file pack must be downloadable as-is", pack.rawFileName!!.endsWith(".txt"))
            }
            if (pack.kind == VoicePackKind.STT) {
                assertTrue("${pack.id} STT pack must carry encoder+decoder+joiner", pack.minOnnxFiles >= 3)
            }
        }
    }
}
