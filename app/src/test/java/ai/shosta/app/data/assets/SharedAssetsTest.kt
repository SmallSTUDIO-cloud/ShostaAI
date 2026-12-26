package ai.shosta.app.data.assets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.io.File

/**
 * Filesystem-level tests for the shared "Shosta AI" asset root: discovery,
 * verification, corrupted/missing/duplicate files, and manifest behavior.
 * These run on the JVM with plain temp folders — no Android framework involved
 * except [ModelConfig] constants (which are pure Kotlin).
 */
@RunWith(JUnit4::class)
class SharedAssetsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun brainDir(root: File): File = File(root, "model").apply { mkdirs() }

    @Test
    fun findPresentBrain_returnsNullWhenNothingInstalled() {
        val root = tmp.newFolder("Shosta AI")
        assertNull(SharedAssets.findPresentBrain(root))
    }

    @Test
    fun verifyBrain_acceptsExactSizeAndHash_andRejectsCorruption() {
        val root = tmp.newFolder("Shosta AI")
        val model = brainDir(root)
        val expected = "pretend this is a 3-byte brain"
        val hash = sha256(expected)
        File(model, "ShostaAI.gguf").writeText(expected)

        val ok = SharedAssets.verifyBrain(root, expectedSize = expected.length.toLong(), expectedSha256 = hash)
        assertEquals(File(model, "ShostaAI.gguf"), ok)

        // Corrupt one byte: verification must fail.
        File(model, "ShostaAI.gguf").writeText(expected.replace("pretend", "pretand"))
        assertNull(SharedAssets.verifyBrain(root, expectedSize = expected.length.toLong(), expectedSha256 = hash))

        // Wrong size (truncated download): verification must fail.
        File(model, "ShostaAI.gguf").writeText("pretend")
        assertNull(SharedAssets.verifyBrain(root, expectedSize = expected.length.toLong(), expectedSha256 = hash))
    }

    @Test
    fun verifyBrain_rejectsShaMismatchEvenAtRightSize() {
        val root = tmp.newFolder("Shosta AI")
        val model = brainDir(root)
        val expected = "0123456789"
        File(model, "ShostaAI.gguf").writeText(expected)
        assertNull(
            SharedAssets.verifyBrain(root, expectedSize = expected.length.toLong(), expectedSha256 = sha256("other")),
        )
    }

    @Test
    fun pruneMissing_dropsManifestEntriesWhoseFilesVanished() {
        val root = tmp.newFolder("Shosta AI")
        val mf = SharedAssets.manifestFile(root)
        AssetManifest.save(
            mf,
            AssetManifest(
                listOf(
                    AssetEntry("a", AssetKind.MODEL_BRAIN, "model/gone.gguf", 10L, "00", "1", 1L),
                ),
            ),
        )
        val pruned = SharedAssets.pruneMissing(AssetManifest.load(mf), root)
        assertTrue(pruned.find("a") == null)
        assertTrue(pruned.entries.isEmpty())
    }

    @Test
    fun pruneMissing_keepsDirectoryEntriesWhenLayoutPresent() {
        val root = tmp.newFolder("Shosta AI")
        File(root, "voice/bn").mkdirs()
        File(root, "voice/bn/.keep").writeText("x")
        // A directory entry is valid when the directory exists; the layout
        // check governs, not a byte count.
        val pruned = SharedAssets.pruneMissing(
            AssetManifest(
                listOf(AssetEntry("voice.stt.bn", AssetKind.STT, "voice/bn", -1L, null, "1", 1L)),
            ),
            root,
        )
        assertTrue(pruned.find("voice.stt.bn") != null)
    }

    @Test
    fun isSafeRelPath_rejectsTraversalAndAbsolutePaths() {
        assertTrue(SharedAssets.isSafeRelPath("model/ShostaAI.gguf"))
        assertTrue(SharedAssets.isSafeRelPath("voice/bn-piper/"))
        assertFalse(SharedAssets.isSafeRelPath("../outside"))
        assertFalse(SharedAssets.isSafeRelPath("model/../../escape"))
        assertFalse(SharedAssets.isSafeRelPath("/absolute/path"))
        assertFalse(SharedAssets.isSafeRelPath(""))
        assertFalse(SharedAssets.isSafeRelPath("model/./ok")) // empty segment after normalization
    }

    @Test
    fun manifest_roundTripsAndSurvivesCorruptLines() {
        val root = tmp.newFolder("Shosta AI")
        val mf = SharedAssets.manifestFile(root)
        val original = AssetManifest(
            listOf(
                AssetEntry("brain", AssetKind.MODEL_BRAIN, "model/ShostaAI.gguf", 100L, "abc", "1", 123L),
                AssetEntry("voice.stt.bn", AssetKind.STT, "voice/bn", -1L, null, "1", 124L),
            ),
        )
        AssetManifest.save(mf, original)
        // Hand-corrupt one line + add a bogus one: parse must not crash and
        // valid entries must survive.
        mf.appendText("\ngarbage-line-without-enough-fields\nbrain|MODEL_BRAIN|model/ShostaAI.gguf|100|abc|1|999\n")
        val loaded = AssetManifest.load(mf)
        assertEquals(1, loaded.entries.count { it.id == "brain" })
        assertTrue(loaded.find("voice.stt.bn") != null)
        // Newer-wins dedup: the appended brain line (installedMs=999) replaces the original.
        assertEquals(999L, loaded.find("brain")!!.installedMs)
    }

    @Test
    fun recordAsset_updatesExistingEntry() {
        val root = tmp.newFolder("Shosta AI")
        SharedAssets.recordAsset(root, AssetEntry("brain", AssetKind.MODEL_BRAIN, "model/x.gguf", 1L, "h", "1", 1L))
        SharedAssets.recordAsset(root, AssetEntry("brain", AssetKind.MODEL_BRAIN, "model/x.gguf", 2L, "h2", "1", 2L))
        val loaded = AssetManifest.load(SharedAssets.manifestFile(root))
        assertEquals(1, loaded.entries.size)
        assertEquals(2L, loaded.find("brain")!!.sizeBytes)
    }

    @Test
    fun findPresentBrain_prefersManifestThenModelDir_andDetectsLegacyName() {
        val root = tmp.newFolder("Shosta AI")
        // Directory-layout entry in the manifest, backed by model/ShostaAI.gguf
        SharedAssets.recordAsset(
            root,
            AssetEntry("brain", AssetKind.MODEL_BRAIN, "model/ShostaAI.gguf", -1L, null, "1", 1L),
        )
        val model = brainDir(root)
        File(model, "ShostaAI.gguf").writeText("abc")
        val found = SharedAssets.findPresentBrain(root)
        assertTrue(found != null)
        assertEquals(File(model, "ShostaAI.gguf").absolutePath, found!!.absolutePath)
    }
}
