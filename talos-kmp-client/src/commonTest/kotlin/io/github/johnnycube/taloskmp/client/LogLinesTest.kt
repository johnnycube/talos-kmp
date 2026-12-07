package io.github.johnnycube.taloskmp.client

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogLinesTest {
    private fun LineSplitter.texts(bytes: ByteString) = feed(bytes).map { it.text }

    private fun LineSplitter.texts(text: String) = texts(text.encodeUtf8())

    @Test
    fun aLineIsDeliveredWhenItsLineFeedArrives() {
        val splitter = LineSplitter(1024)
        assertEquals(emptyList(), splitter.texts("first li"))
        assertEquals(listOf("first line", "second"), splitter.texts("ne\nsecond\nthi"))
        assertEquals(listOf("third"), splitter.texts("rd\n"))
        assertNull(splitter.finish())
    }

    @Test
    fun aChunkThatEndsInsideACharacterDoesNotBreakIt() {
        val bytes = "grüße € 🙂\n".encodeUtf8()
        // Every way to cut the bytes in two, also inside the two, three and four byte characters.
        for (cut in 0..bytes.size) {
            val splitter = LineSplitter(1024)
            val lines = splitter.texts(bytes.substring(0, cut)) + splitter.texts(bytes.substring(cut))
            assertEquals(listOf("grüße € 🙂"), lines, "cut at $cut")
        }
    }

    @Test
    fun bytesThatAreNotUtf8BecomeReplacementCharacters() {
        val splitter = LineSplitter(1024)
        val bytes = byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 'b'.code.toByte(), 0xC3.toByte(), '\n'.code.toByte())
        assertEquals(listOf("a�b�"), splitter.texts(bytes.toByteString()))
    }

    @Test
    fun aCarriageReturnBeforeTheLineFeedIsRemovedAndEmptyLinesStay() {
        val splitter = LineSplitter(1024)
        assertEquals(listOf("one", "", "two\rmore", ""), splitter.texts("one\r\n\ntwo\rmore\n\r\n"))
    }

    @Test
    fun theEndOfTheStreamDeliversWhatIsLeftAsTheLastLine() {
        val splitter = LineSplitter(1024)
        assertEquals(listOf("one"), splitter.texts("one\ntwo"))
        assertEquals("two", splitter.finish()?.text)
        assertNull(splitter.finish())
    }

    @Test
    fun aLineLongerThanTheLimitIsCutOnceAndTheRestOfItSkipped() {
        val splitter = LineSplitter(8)
        // Cut as soon as the line is too long, before its line feed is there.
        val cut = splitter.feed("0123456789".encodeUtf8()).single()
        assertEquals("01234567", cut.text)
        assertTrue(cut.truncated)
        assertEquals(8, cut.size)
        assertEquals(emptyList(), splitter.texts("abcdefghijklmnopqrstuvwxyz"))
        val next = splitter.feed("tail\nnext\n".encodeUtf8()).single()
        assertEquals("next", next.text)
        assertEquals(false, next.truncated)
        // A line of exactly the limit is whole.
        assertEquals(listOf(false), splitter.feed("12345678\n".encodeUtf8()).map { it.truncated })
        // A cut line at the end of the stream leaves nothing behind.
        assertEquals(listOf("abcdefgh"), splitter.texts("abcdefghij"))
        assertNull(splitter.finish())
    }

    @Test
    fun aLineOfExactlyTheLimitIsWholeAlsoWithACarriageReturn() {
        // The carriage return is not text: with it the line has one byte more than the limit before its line feed.
        val whole = LineSplitter(8).feed("12345678\r\nnext\n".encodeUtf8())
        assertEquals(listOf("12345678" to false, "next" to false), whole.map { it.text to it.truncated })
        // The same when the chunk ends between the two.
        val splitter = LineSplitter(8)
        assertEquals(emptyList(), splitter.texts("12345678\r"))
        assertEquals(listOf("12345678" to false), splitter.feed("\n".encodeUtf8()).map { it.text to it.truncated })
        // A carriage return in a line that goes on is text, and the line is too long.
        val long = LineSplitter(8)
        assertEquals(emptyList(), long.texts("12345678\r"))
        assertEquals(listOf("12345678" to true), long.feed("9\nnext\n".encodeUtf8()).map { it.text to it.truncated }.take(1))
        assertEquals("12345678", LineSplitter(8).also { it.feed("12345678\r".encodeUtf8()) }.finish()?.text)
    }

    @Test
    fun aCutNeverSplitsACharacter() {
        // The limit falls inside the three bytes of the euro sign: the cut moves before it.
        val splitter = LineSplitter(8)
        val cut = splitter.feed("123456€789\n".encodeUtf8()).single()
        assertEquals("123456", cut.text)
        assertEquals(6, cut.size)
        // Continuation bytes without a start are not UTF-8: the cut stays at the limit.
        val garbage = LineSplitter(4).feed(ByteArray(12) { 0x80.toByte() }.toByteString()).single()
        assertEquals(4, garbage.size)
    }

    @Test
    fun theBufferHandsOutLinesInOrderAndThenTheEnd() = runTest {
        val buffer = LineBuffer(1024)
        buffer.add(listOf(SplitLine("a", false, 1), SplitLine("b", true, 1)))
        buffer.end()
        assertEquals(LogLine("a"), buffer.take())
        assertEquals(LogLine("b", truncated = true), buffer.take())
        assertNull(buffer.take())
    }

    @Test
    fun aFullBufferDropsItsOldestLinesAndTheNextLineSaysHowMany() = runTest {
        // Room for three lines of 36 bytes each (with the overhead, 100 bytes).
        val buffer = LineBuffer(300)
        buffer.add((1..10).map { SplitLine("line $it", false, 36) })
        assertEquals(LogLine("line 8", skippedBefore = 7), buffer.take())
        assertEquals(LogLine("line 9"), buffer.take())
        buffer.add((11..14).map { SplitLine("line $it", false, 36) })
        assertEquals(LogLine("line 12", skippedBefore = 2), buffer.take())
    }

    @Test
    fun theNewestLineStaysEvenWhenItAloneIsLargerThanTheBuffer() = runTest {
        val buffer = LineBuffer(10)
        buffer.add(listOf(SplitLine("old", false, 3), SplitLine("new", false, 3)))
        assertEquals(LogLine("new", skippedBefore = 1), buffer.take())
    }

    @Test
    fun theBufferCountsBeyondTheRangeOfAnInt() = runTest {
        val buffer = LineBuffer(Int.MAX_VALUE)
        buffer.add(listOf(SplitLine("first", false, Int.MAX_VALUE - 10), SplitLine("second", false, Int.MAX_VALUE - 10)))
        assertEquals(LogLine("second", skippedBefore = 1), buffer.take())
    }

    @Test
    fun aFailureReachesTheCollectorAfterTheLinesThatWait() = runTest {
        val buffer = LineBuffer(1024)
        buffer.add(listOf(SplitLine("last words", false, 10)))
        buffer.end(TalosException.Unavailable("gone"))
        assertEquals("last words", buffer.take()?.text)
        assertEquals("gone", assertFailsWith<TalosException.Unavailable> { buffer.take() }.message)
    }

    @Test
    fun takeWaitsForALine() = runTest {
        val buffer = LineBuffer(1024)
        val taken = mutableListOf<LogLine?>()
        val taker = launch { repeat(2) { taken += buffer.take() } }
        testScheduler.runCurrent()
        assertEquals(emptyList(), taken)
        buffer.add(listOf(SplitLine("late", false, 4)))
        buffer.end()
        taker.join()
        assertEquals(listOf(LogLine("late"), null), taken)
    }
}
