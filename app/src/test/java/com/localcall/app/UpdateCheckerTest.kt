package com.localcall.app

import com.localcall.app.net.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `compares semantic versions numerically`() {
        assertTrue(UpdateChecker.isNewerVersion("1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("v1.0.10", "1.0.2"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(UpdateChecker.isNewerVersion("1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("1.0.1", "1.0.2"))
        assertFalse(UpdateChecker.isNewerVersion("invalid", "1.0.0"))
    }

    @Test
    fun `parses latest GitHub release JSON and selects apk asset`() {
        val json = """
            {
              "tag_name": "v1.2.0",
              "draft": false,
              "prerelease": false,
              "body": "Conference audio improvements",
              "assets": [
                {
                  "name": "HomeLine-mac-v1.2.0.dmg",
                  "browser_download_url": "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-mac-v1.2.0.dmg"
                },
                {
                  "name": "HomeLine-android-v1.2.0.apk",
                  "browser_download_url": "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-android-v1.2.0.apk"
                }
              ]
            }
        """.trimIndent()

        val update = UpdateChecker.parseReleaseJson(json, "1.0.0")
        assertEquals("1.2.0", update?.version)
        assertEquals(
            "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-android-v1.2.0.apk",
            update?.apkUrl
        )
        assertEquals("Conference audio improvements", update?.notes)

        assertNull(UpdateChecker.parseReleaseJson(json, "1.2.0"))
        assertNull(UpdateChecker.parseReleaseJson("{}", "1.0.0"))
    }
}
