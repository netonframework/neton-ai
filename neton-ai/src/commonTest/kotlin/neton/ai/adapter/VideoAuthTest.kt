package neton.ai.adapter

import kotlin.test.*
import neton.ai.adapter.video.VideoAuth

class VideoAuthTest {
    @Test fun malformedPairsFailClosed() {
        assertEquals("token",VideoAuth.kling("token"))
        for (bad in listOf("a|","|b","a|b|c")) {
            assertFails { VideoAuth.kling(bad) }
            assertFails { VideoAuth.jimeng(bad,"https://example.test","a=b","{}") }
        }
        assertFails { VideoAuth.jimeng("a|b","https://example.test/path","a=b","{}") }
    }

    // Fixed UTC and synthetic credentials. Expected signatures generated with Python hmac.
    @Test fun klingFixedClock() {
        val jwt = VideoAuth.kling("fixture|fixture-secret", 1700000000)
        assertEquals("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJmaXh0dXJlIiwiZXhwIjoxNzAwMDAxODAwLCJuYmYiOjE2OTk5OTk5OTV9.LwH-S7avBxWv0y-1CS6d6QDsKgSoGbL-zIY57nfhSAA", jwt)
    }

    @Test fun jimengFinalUtf8Bytes() {
        val headers = VideoAuth.jimeng("fixture|fixture-secret", "https://example.test",
            "Action=CVSync2AsyncSubmitTask&Version=2022-08-31", """{"prompt":"云"}""",
            kotlin.time.Instant.fromEpochSeconds(1700000000))
        assertEquals("20231114T221320Z", headers["X-Date"])
        assertEquals("b65286490a94e8169bba865778dc4435be0aa899673715cf14f5ee89e1486ed8", headers["X-Content-Sha256"])
        assertEquals("aecf0a0e7ce239fd0653a7081a858ad63756bfb528dbf4fb5b1e95a54dd465b0", headers.getValue("Authorization").substringAfter("Signature="))
    }
}
