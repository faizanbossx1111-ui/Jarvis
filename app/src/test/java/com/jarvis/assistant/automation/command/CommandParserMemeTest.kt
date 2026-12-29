package com.jarvis.assistant.automation.command

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserMemeTest {

    @Test
    fun parseSingleMemeWithoutExtension() {
        val cases = listOf(
            "welcome play karo" to "welcome",
            "welcome audio play karo" to "welcome",
            "वेलकम ऑडियो प्ले करो" to "वेलकम",
            "hansi wali audio play karo" to "hansi",
            "हंसी वाला डायलॉग प्ले करो" to "हंसी",
            "koyal play karo" to "koyal",
            "meme play karo hansi" to "hansi"
        )

        for ((input, expectedQuery) in cases) {
            val result = CommandParser.parse(input)
            assertTrue("Expected PlayMeme for '$input', got ${result.command}", result.command is JarvisCommand.PlayMeme)
            val cmd = result.command as JarvisCommand.PlayMeme
            assertEquals("Wrong query for '$input'", expectedQuery, cmd.query)
            assertNull("Expected null duration for '$input'", cmd.durationSeconds)
        }
    }

    @Test
    fun parseTimedMemePlay() {
        val r1 = CommandParser.parse("funny wali audio 5 second tak play karo")
        assertTrue(r1.command is JarvisCommand.PlayMeme)
        assertEquals("funny", (r1.command as JarvisCommand.PlayMeme).query)
        assertEquals(5, (r1.command as JarvisCommand.PlayMeme).durationSeconds)

        val r2 = CommandParser.parse("फनी वाली ऑडियो 5 सेकंड तक प्ले करो")
        assertTrue(r2.command is JarvisCommand.PlayMeme)
        assertEquals("फनी", (r2.command as JarvisCommand.PlayMeme).query)
        assertEquals(5, (r2.command as JarvisCommand.PlayMeme).durationSeconds)

        val r3 = CommandParser.parse("hansi audio 2 minute tak chalao")
        assertTrue(r3.command is JarvisCommand.PlayMeme)
        assertEquals("hansi", (r3.command as JarvisCommand.PlayMeme).query)
        assertEquals(120, (r3.command as JarvisCommand.PlayMeme).durationSeconds)

        val r4 = CommandParser.parse("welcome 10 sec play karo")
        assertTrue(r4.command is JarvisCommand.PlayMeme)
        assertEquals("welcome", (r4.command as JarvisCommand.PlayMeme).query)
        assertEquals(10, (r4.command as JarvisCommand.PlayMeme).durationSeconds)
    }

    @Test
    fun parsePlayAllMemes() {
        val cases = listOf(
            "meme list mein se saari audio play karo",
            "मीम लिस्ट में से सारी ऑडियो प्ले करो",
            "sabhi meme play karo",
            "saari meme audio chalao",
            "play all memes"
        )

        for (input in cases) {
            val result = CommandParser.parse(input)
            assertTrue("Expected PlayAllMemes for '$input', got ${result.command}", result.command is JarvisCommand.PlayAllMemes)
        }
    }

    @Test
    fun parseStopMemeCommands() {
        val cases = listOf(
            "stop",
            "ruk",
            "ruk jao",
            "band karo",
            "audio band karo",
            "meme band karo",
            "स्टॉप",
            "रुक जाओ",
            "रोक दो",
            "बंद करो",
            "ऑडियो बंद करो"
        )

        for (input in cases) {
            val result = CommandParser.parse(input)
            assertTrue("Expected StopMeme for '$input', got ${result.command}", result.command is JarvisCommand.StopMeme)
        }
    }

    @Test
    fun explicitYouTubeCommandDoesNotRouteToMeme() {
        val concrete = CommandParser.parse("youtube par believer song play karo")
        assertTrue("Expected PlayYouTube, got ${concrete.command}", concrete.command is JarvisCommand.PlayYouTube)
        assertEquals("believer", (concrete.command as JarvisCommand.PlayYouTube).query)

        val generic = CommandParser.parse("youtube par song play karo")
        assertTrue("Generic YouTube command must not route to PlayMeme", generic.command !is JarvisCommand.PlayMeme)
    }
}
