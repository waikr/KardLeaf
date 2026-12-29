package com.kangle.kardleaf.data.sync

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WebDavFilesTest {
    private val base = "/dav/notes/"
    private fun client(server: MockWebServer) = WebDavFiles(server.url("/dav/").toString(), "user", "secret", "notes")
    private fun item(path: String, dir: Boolean = false, tag: String = "opaque"): String {
        val type = if (dir) "<d:collection/>" else ""
        return """<d:response><d:href>$path</d:href><d:propstat>
        <d:prop><d:resourcetype>$type</d:resourcetype><d:getcontentlength>3</d:getcontentlength>
        <d:getetag>"$tag"</d:getetag><d:getlastmodified>Tue, 15 Sep 2026 00:00:00 GMT</d:getlastmodified></d:prop>
        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
    }
    private fun multi(vararg rows: String) = MockResponse().setResponseCode(207)
        .setBody("""<d:multistatus xmlns:d="DAV:">${rows.joinToString("")}</d:multistatus>""")

    @Test fun walksCollectionsAndPreservesUnicodeSpacesPercentAndPlus() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(multi(item(base, true), item(base + ".hidden-private/", true), item(base + ".n.kardleaf-sync-tmp")))
            server.enqueue(multi(item(base + ".hidden-private/", true), item(base + ".hidden-private/%E7%AC%94%20+%25.md")))
            val files = client(server).list().files
            assertEquals(setOf(".hidden-private", ".hidden-private/笔 +%.md"), files.keys)
            assertEquals("opaque", files.getValue(".hidden-private/笔 +%.md").uid)
            val first = server.takeRequest()
            assertEquals("PROPFIND", first.method)
            assertEquals(base, first.path)
            assertEquals("1", first.getHeader("Depth"))
            assertTrue(first.getHeader("Authorization")!!.startsWith("Basic "))
            assertEquals(base + ".hidden-private/", server.takeRequest().path)
        }
    }

    @Test fun partialAndMalformedResponsesFailClosed() {
        for (response in listOf(
            multi(item(base, true), item(base + "n").replace("200 OK", "403 Forbidden")),
            multi(item(base, true), item(base + "%2e%2e/escape")),
            multi(item(base, true), item("/dav/other/n")), multi(),
            MockResponse().setResponseCode(401).setBody("secret"), MockResponse().setBody("<html>login</html>"),
        )) {
            MockWebServer().use { server ->
                server.enqueue(response)
                val error = assertThrows(Exception::class.java) { runBlocking { client(server).list() } }
                assertFalse(syncError(error).contains("secret"))
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun subtree404CannotInvalidatePair() {
        MockWebServer().use { server ->
            server.enqueue(multi(item(base, true), item(base + "folder/", true)))
            server.enqueue(MockResponse().setResponseCode(404))
            assertThrows(DavException::class.java) { runBlocking { client(server).list() } }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun paginationRejectsOffsiteCredentialsAndPartialPages() = runBlocking {
        fun first(next: String) = multi(item(base, true), item(base + "one")).setHeader("Link", "<$next>; rel=\"next\"")
        MockWebServer().use { server ->
            server.enqueue(first("?page=2"))
            server.enqueue(multi(item(base, true), item(base + "two")))
            assertEquals(setOf("one", "two"), client(server).list().files.keys)
            server.takeRequest()
            assertEquals(base + "?page=2", server.takeRequest().path)
            server.enqueue(first("https://other.invalid/"))
            assertThrows(IllegalArgumentException::class.java) { runBlocking { client(server).list() } }
            server.enqueue(first("?page=2"))
            server.enqueue(MockResponse().setResponseCode(404))
            assertThrows(java.io.IOException::class.java) { runBlocking { client(server).list() } }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun discoverOnlyDirectFoldersAndNeverCreateOnImport() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(multi(item(base, true), item(base + "Work%20A/", true), item(base + "readme.md")))
            assertEquals(listOf("Work A"), client(server).vaultNames())
            val list = server.takeRequest()
            assertEquals("1", list.getHeader("Depth"))
            assertEquals(base, list.path)
            server.enqueue(MockResponse().setResponseCode(404))
            val vault = WebDavFiles(server.url("/dav/").toString(), "user", "secret", "notes/Work A", createRoot = false)
            assertThrows(DavException::class.java) { runBlocking { vault.list() } }
            assertEquals(base + "Work%20A/", server.takeRequest().path)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun missingRootIsDoubleCheckedAndRecreated() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setResponseCode(404)) }
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(multi(item(base, true)))
            assertTrue(client(server).list().recreatedRoot)
            assertEquals(listOf("PROPFIND", "PROPFIND", "MKCOL", "PROPFIND"),
                List(4) { server.takeRequest().method })
        }
    }

    @Test fun conditionalPutReadMoveAndDelete() = runBlocking {
        MockWebServer().use { server ->
            val c = client(server)
            val file = File.createTempFile("dav-test-", ".bin")
            try {
                file.writeText("abc")
                server.enqueue(MockResponse().setResponseCode(201))
                server.enqueue(multi(item(base + "n")))
                val state = c.write("n", file, 2, null)
                assertEquals("*", server.takeRequest().getHeader("If-None-Match"))
                server.takeRequest()
                server.enqueue(MockResponse().setBody("def").setHeader("ETag", "\"opaque\""))
                c.read("n", file, state)
                assertEquals("def", file.readText())
                assertEquals("\"opaque\"", server.takeRequest().getHeader("If-Match"))
                server.enqueue(MockResponse().setResponseCode(201))
                server.enqueue(multi(item(base + "m")))
                c.move("n", "m", state)
                assertEquals(server.url(base + "m").toString(), server.takeRequest().getHeader("Destination"))
                server.takeRequest()
                server.enqueue(MockResponse().setResponseCode(204))
                server.enqueue(MockResponse().setResponseCode(404))
                c.delete("m", state)
                assertEquals("DELETE", server.takeRequest().method)
            } finally { file.delete() }
        }
    }

    @Test fun digestChallengeIsRetriedOnceAndReusedForSubfolders() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401)
                .setHeader("WWW-Authenticate", "Digest realm=\"vault\", nonce=\"nonce\", algorithm=MD5, qop=\"auth,auth-int\""))
            server.enqueue(multi(item(base, true), item(base + "sub/", true)))
            server.enqueue(multi(item(base + "sub/", true)))
            client(server).list()
            assertTrue(server.takeRequest().getHeader("Authorization")!!.startsWith("Basic "))
            val header = server.takeRequest().getHeader("Authorization")!!
            assertTrue(header.startsWith("Digest ") && header.contains("nc=00000001"))
            assertFalse(header.contains("secret"))
            assertTrue(server.takeRequest().getHeader("Authorization")!!.contains("nc=00000002"))
        }
    }

    @Test fun expiredConditionalWriteIsNeverRetriedOrPublished() = runBlocking {
        MockWebServer().use { server ->
            val c = client(server)
            val file = File.createTempFile("conditional-", ".bin")
            try {
                file.writeText("abc")
                val expected = SyncStat(3, etag = "\"v1\"")
                for (code in listOf(201, 412, 412, 204, 412)) server.enqueue(MockResponse().setResponseCode(code))
                c.prepareWrite("n", expected, 3)
                try { c.write("n", file, 2, expected); fail() } catch (e: DavException) { assertEquals(412, e.status) }
                assertEquals(5, server.requestCount)
                repeat(4) { assertTrue(server.takeRequest().path!!.endsWith(".kardleaf-sync-tmp")) }
                assertEquals(expected.etag, server.takeRequest().getHeader("If-Match"))
                server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"v2\""))
                c.prepareWrite("n", expected, 3)
                assertEquals("v2", c.write("n", file, 2, expected).uid)
                assertEquals(6, server.requestCount)
            } finally { file.delete() }
        }
    }

    @Test fun ignoredConditionsFallBackToFreshProperties() = runBlocking {
        MockWebServer().use { server ->
            val c = client(server)
            for (code in listOf(201, 204, 204, 204)) server.enqueue(MockResponse().setResponseCode(code))
            server.enqueue(multi(item(base + "n", tag = "changed")))
            assertThrows(IllegalStateException::class.java) {
                runBlocking { c.prepareWrite("n", SyncStat(3, etag = "\"v1\""), 3) }
            }
            repeat(4) { server.takeRequest() }
            assertEquals("PROPFIND", server.takeRequest().method)
            assertEquals(5, server.requestCount)
        }
        Unit
    }

    @Test fun prunedFoldersDoNotIssueChildRequests() = runBlocking {
        MockWebServer().use { server ->
            val c = WebDavFiles(server.url("/dav/").toString(), "user", "secret", "notes", descend = SyncRules(expressions = "NONE node_modules/")::descend)
            server.enqueue(multi(item(base, true), item(base + "node_modules/", true), item(base + "n")))
            assertTrue("n" in c.list().files)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun nextcloudChunksUseUploadCollectionThenPublishWithMove() = runBlocking {
        MockWebServer().use { server ->
            val c = WebDavFiles(server.url("/dav/files/user/").toString(), "user", "secret", "notes", nextcloud = true)
            val file = File.createTempFile("nc-test-", ".bin")
            try {
                file.writeBytes(ByteArray(PART_SIZE))
                repeat(2) { server.enqueue(MockResponse().setResponseCode(201)) }
                server.enqueue(MockResponse().setResponseCode(404))
                server.enqueue(MockResponse().setResponseCode(201))
                val path = "/dav/files/user/notes/n"
                server.enqueue(multi(item(path).replace(">3</d:getcontentlength>", ">$PART_SIZE</d:getcontentlength>")))
                assertEquals(PART_SIZE.toLong(), c.write("n", file, 2, null).size)
                val folder = server.takeRequest()
                assertEquals("MKCOL", folder.method)
                assertTrue(folder.path!!.startsWith("/dav/uploads/user/"))
                val chunk = server.takeRequest()
                assertEquals("${folder.path}1", chunk.path)
                assertEquals(PART_SIZE.toString(), chunk.getHeader("OC-Total-Length"))
                server.takeRequest()
                val move = server.takeRequest()
                assertEquals("MOVE", move.method)
                assertEquals("${folder.path}.file", move.path)
                assertEquals(server.url(path).toString(), move.getHeader("Destination"))
            } finally { file.delete() }
        }
    }
}
