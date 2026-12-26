package ai.shosta.app.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Layout verification for an installed pack — the same rule the downloader,
 * the SAF importer and the manifest reconciler use. Pure filesystem, no
 * Android framework involved.
 */
class VoicePackLayoutTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sttSpec() = VoicePackSpec(
        id = "stt-test",
        title = "test",
        url = "https://example.invalid/stt.tar.bz2",
        archiveBytes = 0L,
        installDirName = "stt-test",
        kind = VoicePackKind.STT,
        minOnnxFiles = 3,
        minFiles = 4,
    )

    private fun lexiconSpec() = VoicePackSpec(
        id = "lex-test",
        title = "test",
        url = "https://example.invalid/lexicon.txt",
        archiveBytes = 1_024L,
        installDirName = "lex-test",
        kind = VoicePackKind.LEXICON,
        minOnnxFiles = 0,
        minFiles = 1,
        rawFileName = "lexicon-test.txt",
    )

    private fun write(dir: File, name: String, bytes: Int) {
        dir.mkdirs()
        File(dir, name).writeBytes(ByteArray(bytes) { it.toByte() })
    }

    @Test
    fun completeSttLayoutPasses() {
        val dir = tmp.newFolder("stt-test")
        write(dir, "encoder.int8.onnx", 128)
        write(dir, "decoder.onnx", 32)
        write(dir, "joiner.int8.onnx", 64)
        write(dir, "tokens.txt", 10)
        assertTrue(VoicePackLayout.isInstalledIn(dir, sttSpec()))
    }

    @Test
    fun missingTokensFailsStt() {
        val dir = tmp.newFolder("stt-test")
        write(dir, "encoder.int8.onnx", 128)
        write(dir, "decoder.onnx", 32)
        write(dir, "joiner.int8.onnx", 64)
        write(dir, "config.json", 10)
        assertFalse(VoicePackLayout.isInstalledIn(dir, sttSpec()))
    }

    @Test
    fun zeroByteOnnxDoesNotCount() {
        val dir = tmp.newFolder("stt-test")
        write(dir, "encoder.int8.onnx", 0)
        write(dir, "decoder.onnx", 32)
        write(dir, "joiner.int8.onnx", 64)
        write(dir, "tokens.txt", 10)
        assertFalse(VoicePackLayout.isInstalledIn(dir, sttSpec()))
    }

    @Test
    fun tooFewFilesFailsEvenWithOnnxAndTokens() {
        val dir = tmp.newFolder("stt-test")
        write(dir, "encoder.int8.onnx", 128)
        write(dir, "decoder.onnx", 32)
        write(dir, "joiner.int8.onnx", 64)
        write(dir, "tokens.txt", 10)
        // 4 files = exactly minFiles → passes; remove tokens.txt content
        // requirement by testing a 3-file directory instead.
        val small = tmp.newFolder("stt-small")
        write(small, "encoder.int8.onnx", 128)
        write(small, "decoder.onnx", 32)
        write(small, "joiner.int8.onnx", 64)
        assertFalse(VoicePackLayout.isInstalledIn(small, sttSpec()))
    }

    @Test
    fun lexiconPackDoesNotRequireTokens() {
        val dir = tmp.newFolder("lex-test")
        write(dir, "lexicon-test.txt", 1_024)
        assertTrue(VoicePackLayout.isInstalledIn(dir, lexiconSpec()))
    }

    @Test
    fun lexiconPackRequiresExactByteSize() {
        val dir = tmp.newFolder("lex-test")
        write(dir, "lexicon-test.txt", 1_023) // one byte short
        assertFalse(VoicePackLayout.isInstalledIn(dir, lexiconSpec()))
        write(dir, "lexicon-test.txt", 1_025) // one byte long
        assertFalse(VoicePackLayout.isInstalledIn(dir, lexiconSpec()))
    }

    @Test
    fun missingDirectoryFails() {
        assertFalse(VoicePackLayout.isInstalledIn(File(tmp.root, "nope"), sttSpec()))
    }
}
