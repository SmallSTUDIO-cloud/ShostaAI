package ai.shosta.app.data.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class ArtifactLedgerTest {

    private fun sha256OfBytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun emptyArtifactHasEmptyDigest() {
        val ledger = ArtifactLedger("a.html", "html")
        val s = ledger.finish()
        assertEquals(0, s.segmentCount)
        assertEquals(0L, s.totalBytes)
        assertEquals(sha256OfBytes(ByteArray(0)), s.sha256Hex)
    }

    @Test
    fun singleSegmentHashMatchesDirectHash() {
        val ledger = ArtifactLedger("a.html", "html")
        val seg = ledger.append("<h1>Shosta</h1>")
        assertEquals("<h1>Shosta</h1>".toByteArray().size.toLong(), seg.byteCount)
        assertEquals(sha256OfBytes("<h1>Shosta</h1>".toByteArray()), seg.sha256Hex)
        assertEquals(seg.byteCount, seg.endOffset)
    }

    @Test
    fun multipartHashEqualsConcatenatedHash() {
        val whole = "<!DOCTYPE html><html><head><title>T</title></head><body>hi</body></html>"
        val parts = listOf("<!DOCTYPE html><html>", "<head><title>T</title></head>", "<body>hi</body></html>")

        val a = ArtifactLedger("a.html", "html")
        parts.forEach(a::append)
        val sa = a.finish()

        val b = ArtifactLedger("b.html", "html")
        b.append(whole)
        val sb = b.finish()

        assertEquals(sb.sha256Hex, sa.sha256Hex)
        assertEquals(sb.totalBytes, sa.totalBytes)
    }

    @Test
    fun utf8ByteCountingIsExact() {
        val ledger = ArtifactLedger("u.txt", "text")
        // Bengali (3 bytes per codepoint in UTF-8), ASCII, and 4-byte emoji
        val content = "কোডে \uD83D\uDE80 x^2"
        val seg = ledger.append(content)
        assertEquals(content.toByteArray(Charsets.UTF_8).size.toLong(), seg.byteCount)
        assertEquals(21L, seg.byteCount) // 4 Bengali codepoints (3B) + 2 ASCII + 4-byte rocket = exact
        assertEquals(12L, "কোডে".toByteArray(Charsets.UTF_8).size.toLong())
    }

    @Test
    fun structuralCheckpointExactByteOffset() {
        val ledger = ArtifactLedger("p.html", "html")
        val before = "<!DOCTYPE html><html><head><title>T</title></head>"
        ledger.append(before)
        ledger.append("<body>done</body></html>")
        val cps = ledger.checkpoints()
        assertTrue("expected at least one checkpoint", cps.isNotEmpty())
        val head = cps.first { it.label == "html:/head" }
        val expectedOffset = before.toByteArray().size.toLong()
        assertEquals(expectedOffset, head.byteOffset)
        // The checkpoint digest must equal a fresh digest of exactly the bytes before it.
        assertEquals(sha256OfBytes(before.toByteArray()), head.sha256Hex)
    }

    @Test
    fun checkpointStraddlingSegmentsIsDetected() {
        val ledger = ArtifactLedger("s.html", "html")
        ledger.append("<html><bo")
        ledger.append("dy>content</bo")
        ledger.append("dy></html>")
        assertTrue(ledger.checkpoints().any { it.label == "html:/body" || it.label == "html:/html" })
        val total = ledger.finish().totalBytes
        assertEquals("<html><body>content</body></html>".toByteArray().size.toLong(), total)
    }

    @Test
    fun checkpointHashesMatchReplay() {
        // The exact-prefix digest stored at a checkpoint must equal a digest
        // computed over that exact byte prefix from scratch.
        val ledger = ArtifactLedger("c.html", "html")
        val content = "ab</head>cd</body>ef"
        ledger.append(content)
        val cps = ledger.checkpoints()
        val head = cps.first { it.label == "html:/head" }
        val prefix = content.substring(0, content.indexOf("</head>") + "</head>".length)
        assertEquals(prefix.toByteArray().size.toLong(), head.byteOffset)
        assertEquals(sha256OfBytes(prefix.toByteArray()), head.sha256Hex)
    }

    @Test
    fun finishIsIdempotent() {
        val ledger = ArtifactLedger("i.html", "html")
        ledger.append("x")
        val a = ledger.finish()
        val b = ledger.finish()
        assertEquals(a, b)
    }

    @Test
    fun appendingAfterFinishThrows() {
        val ledger = ArtifactLedger("x.html", "html")
        ledger.append("x")
        ledger.finish()
        try {
            ledger.append("y")
            throw AssertionError("expected exception")
        } catch (e: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun segmentSequenceIsOneBasedAndOrdered() {
        val ledger = ArtifactLedger("o.html", "html")
        val s1 = ledger.append("aa")
        val s2 = ledger.append("bb")
        val s3 = ledger.append("cc")
        assertEquals(listOf(1, 2, 3), listOf(s1.seq, s2.seq, s3.seq))
        assertEquals(2, s1.byteCount)
        assertEquals(4, s2.endOffset)
        assertEquals(6, s3.endOffset)
    }

    @Test
    fun distinctArtifactsDistinctNamesBehave() {
        val a = ArtifactLedger("a", "html")
        val b = ArtifactLedger("b", "html")
        a.append("same content")
        b.append("same content")
        assertNotEquals(a.name, b.name)
        assertEquals(a.finish().sha256Hex, b.finish().sha256Hex)
    }
}
