package com.yaleem.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NewsTest {

    private val rss = """
        <rss><channel>
          <item><title>First headline &amp; more</title><link>https://x/1</link></item>
          <item><title><![CDATA[Second story]]></title><link>https://x/2</link></item>
          <item><title>First headline &amp; more</title><link>https://x/3</link></item>
          <item><title>   </title></item>
        </channel></rss>
    """.trimIndent()

    @Test
    fun `titles are extracted, unescaped and deduplicated`() {
        val titles = News.parseTitles(rss)
        assertEquals(listOf("First headline & more", "Second story"), titles)
    }

    @Test
    fun `limit is respected`() {
        assertTrue(News.parseTitles(rss, limit = 1).size == 1)
    }

    @Test
    fun `broken xml yields no titles instead of throwing`() {
        assertTrue(News.parseTitles("<rss><channel><item><title>x").isEmpty())
    }
}
