package com.autodeck.headunit.update

import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun `historico le versoes e reconstrucao aponta para o commit original`() {
        val full = "a".repeat(40)
        val orig = "b".repeat(40)
        val body = """
            [
              {"versionCode":500000,"versionName":"3.1.500000","builtAt":"2026-12-04T13:05Z",
               "commit":"aaaaaaa","commitFull":"$full","message":"fix: som","branch":"hondadeck-web","rebuiltFrom":"$orig"},
              {"versionCode":0,"versionName":"","builtAt":"2026-12-01T10:00:00-03:00",
               "commit":"ccccccc","commitFull":"${"c".repeat(40)}","message":"feat: km","branch":"hondadeck-web","rebuiltFrom":""},
              {"versionCode":1}
            ]
        """.trimIndent()

        val list = AppUpdater.parseHistoryJson(body)

        assertEquals(2, list.size)
        assertEquals(orig, list[0].sourceCommit)
        assertEquals("c".repeat(40), list[1].sourceCommit)
        assertEquals(0, list[1].code)
    }

    @Test
    fun `version json traz o commit reconstruido`() {
        val r = AppUpdater.parseVersionJson(
            """{"versionCode":42,"versionName":"3.1.42","builtAt":"x","completoBytes":10,"rebuiltFrom":"${"d".repeat(40)}"}"""
        )
        assertEquals(42, r.code)
        assertEquals("d".repeat(40), r.rebuiltFrom)
    }
}
