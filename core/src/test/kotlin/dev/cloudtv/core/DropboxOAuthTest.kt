package dev.cloudtv.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer as MockHttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DropboxOAuthTest {
    private class MemoryStore(initial: DropboxCredential? = null) : DropboxCredentialStore {
        @Volatile var current: DropboxCredential? = initial
        override fun load(): DropboxCredential? = current
        override fun save(credential: DropboxCredential) {
            current = credential
        }
        override fun clear() {
            current = null
        }
    }

    private class FakeTokenClient : DropboxTokenClient {
        var exchangeHandler: (String, String, String) -> DropboxTokenResponse = { _, _, _ ->
            DropboxTokenResponse("access-1", 14_400, "refresh-1", "dbid:account-1", DROPBOX_SCOPES)
        }
        var refreshHandler: (String) -> DropboxTokenResponse = { _ ->
            DropboxTokenResponse("access-refreshed", 14_400, null, "dbid:account-1", DROPBOX_SCOPES)
        }
        var revokeHandler: (String) -> Unit = {}

        val refreshCalls = AtomicInteger()
        val revokedTokens = CopyOnWriteArrayList<String>()

        override fun exchangeCode(code: String, codeVerifier: String, redirectUri: String): DropboxTokenResponse =
            exchangeHandler(code, codeVerifier, redirectUri)

        override fun refreshToken(refreshToken: String): DropboxTokenResponse {
            refreshCalls.incrementAndGet()
            return refreshHandler(refreshToken)
        }

        override fun revokeToken(accessToken: String) {
            revokedTokens += accessToken
            revokeHandler(accessToken)
        }
    }

    private val redirectUri = "db-synthetic0test0key://dev.cloudtv.bridge/oauth2redirect"
    private val config = DropboxOAuthConfig("synthetic0test0key", redirectUri)
    private var server: MockHttpServer? = null

    @After
    fun tearDown() {
        server?.stop(0)
    }

    private fun queryMap(url: String): Map<String, String> =
        URI(url).rawQuery.orEmpty().split('&').filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

    @Test
    fun `pkce s256 matches rfc 7636 test vector`() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, DropboxPkce.challengeS256(verifier))
    }

    @Test
    fun `authorize url requests offline pkce with minimal scopes and no secret`() {
        val pendingA = DropboxPkce.newPending(redirectUri, nowMs = 1_000L)
        val pendingB = DropboxPkce.newPending(redirectUri, nowMs = 1_000L)
        assertNotEquals(pendingA.codeVerifier, pendingB.codeVerifier)
        assertNotEquals(pendingA.state, pendingB.state)
        assertTrue(pendingA.codeVerifier.length >= 43)

        val url = DropboxPkce.buildAuthorizeUrl(config, pendingA)
        val params = queryMap(url)
        assertEquals("synthetic0test0key", params["client_id"])
        assertEquals("code", params["response_type"])
        assertEquals("S256", params["code_challenge_method"])
        assertEquals(DropboxPkce.challengeS256(pendingA.codeVerifier), params["code_challenge"])
        assertEquals("offline", params["token_access_type"])
        assertEquals(DROPBOX_SCOPES, params["scope"])
        assertEquals(redirectUri, params["redirect_uri"])
        assertEquals(pendingA.state, params["state"])
        assertFalse(url.contains("secret", ignoreCase = true))
        assertFalse(url.contains("account_info"))
    }

    @Test
    fun `callback validation rejects wrong target, stale state, expiry and replays`() {
        val pending = DropboxPkce.newPending(redirectUri, nowMs = 10_000L)
        val valid = "$redirectUri?code=auth-code-123&state=${pending.state}"

        assertEquals(
            DropboxCallbackResult.Authorized("auth-code-123"),
            DropboxPkce.parseCallback(valid, redirectUri, pending, nowMs = 15_000L),
        )
        assertEquals(
            DropboxCallbackResult.Cancelled,
            DropboxPkce.parseCallback("$redirectUri?error=access_denied&state=${pending.state}", redirectUri, pending, nowMs = 15_000L),
        )
        val failed = DropboxPkce.parseCallback(
            "$redirectUri?error=server_error&error_description=sensitive-secret&state=${pending.state}",
            redirectUri, pending, nowMs = 15_000L,
        )
        assertTrue(failed is DropboxCallbackResult.Failed)
        assertFalse((failed as DropboxCallbackResult.Failed).reason.contains("sensitive-secret"))

        assertEquals(DropboxCallbackResult.Ignored, DropboxPkce.parseCallback(valid, redirectUri, null, nowMs = 15_000L))
        assertEquals(
            DropboxCallbackResult.Ignored,
            DropboxPkce.parseCallback("$redirectUri?code=c&state=wrong-state", redirectUri, pending, nowMs = 15_000L),
        )
        assertEquals(
            DropboxCallbackResult.Ignored,
            DropboxPkce.parseCallback("other://dev.cloudtv.bridge/oauth2redirect?code=c&state=${pending.state}", redirectUri, pending, nowMs = 15_000L),
        )
        assertEquals(
            DropboxCallbackResult.Ignored,
            DropboxPkce.parseCallback("db-synthetic0test0key://wrong.host/oauth2redirect?code=c&state=${pending.state}", redirectUri, pending, nowMs = 15_000L),
        )
        assertEquals(
            DropboxCallbackResult.Ignored,
            DropboxPkce.parseCallback("db-synthetic0test0key://dev.cloudtv.bridge/wrong?code=c&state=${pending.state}", redirectUri, pending, nowMs = 15_000L),
        )
        assertEquals(
            DropboxCallbackResult.Ignored,
            DropboxPkce.parseCallback(valid, redirectUri, pending, nowMs = 10_000L + DropboxPkce.DEFAULT_TTL_MS + 1L),
        )
        assertEquals(
            DropboxCallbackResult.Ignored,
            DropboxPkce.parseCallback(valid, redirectUri, pending, nowMs = 9_999L),
        )
    }

    @Test
    fun `concurrent refreshes happen once per account and respect expiry skew`() {
        val now = AtomicLong(1_000_000L)
        val store = MemoryStore(DropboxCredential("dbid:acc-1", "rt-1", DROPBOX_SCOPES))
        val client = FakeTokenClient()
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        client.refreshHandler = {
            entered.countDown()
            gate.await(5, TimeUnit.SECONDS)
            DropboxTokenResponse("at-new", 300, null, "dbid:acc-1", DROPBOX_SCOPES)
        }
        val manager = DropboxTokenManager(store, client, clock = now::get, expirySkewMs = 120_000L)

        val pool = Executors.newFixedThreadPool(10)
        try {
            val futures = (1..10).map { pool.submit<String> { manager.token(null) } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread.sleep(50)
            gate.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertTrue(results.all { it == "at-new" })
            assertEquals(1, client.refreshCalls.get())
            assertEquals("rt-1", store.current?.refreshToken)

            // Advance inside expiry skew window -> triggers fresh refresh.
            now.addAndGet(181_000L)
            client.refreshHandler = {
                DropboxTokenResponse("at-rotated", 300, "rt-2", "dbid:acc-1", DROPBOX_SCOPES)
            }
            assertEquals("at-rotated", manager.token(null))
            assertEquals(2, client.refreshCalls.get())
            assertEquals("rt-2", store.current?.refreshToken)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `revocation clears credentials while transient failure preserves them`() {
        val store = MemoryStore(DropboxCredential("dbid:acc-1", "rt-1", DROPBOX_SCOPES))
        val client = FakeTokenClient()
        val changes = CopyOnWriteArrayList<String?>()
        val manager = DropboxTokenManager(store, client, onStateChanged = { changes += it })

        client.refreshHandler = { throw IOException("temporary network error") }
        assertThrows(IOException::class.java) { manager.token(null) }
        assertNotNull("transient failure must keep refresh token", store.current)

        client.refreshHandler = { throw AccessLostException("authorization revoked") }
        assertThrows(AccessLostException::class.java) { manager.token(null) }
        assertNull(store.current)
        assertNull(manager.accountId)
        assertEquals(listOf<String?>(null), changes.toList())
    }

    @Test
    fun `disconnect invalidates in-flight refresh and clears locally even offline`() {
        val store = MemoryStore(DropboxCredential("dbid:acc-1", "rt-1", DROPBOX_SCOPES))
        val client = FakeTokenClient()
        val refreshStarted = CountDownLatch(1)
        val allowRefreshReturn = CountDownLatch(1)
        client.refreshHandler = {
            refreshStarted.countDown()
            allowRefreshReturn.await(5, TimeUnit.SECONDS)
            DropboxTokenResponse("late-access-token", 3_600, "late-refresh", "dbid:acc-1", DROPBOX_SCOPES)
        }
        client.revokeHandler = { throw IOException("offline") }
        val manager = DropboxTokenManager(store, client)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val refreshFuture = executor.submit<Throwable?> {
                try {
                    manager.token(null)
                    null
                } catch (e: Throwable) {
                    e
                }
            }
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { manager.disconnect() }
            assertNull(store.current)
            assertNull(manager.accountId)

            allowRefreshReturn.countDown()
            val refreshError = refreshFuture.get(5, TimeUnit.SECONDS)
            assertTrue("late refresh must fail", refreshError is AccessLostException)
            assertNull("late refresh must not restore credentials", store.current)
            assertNull(manager.accountId)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `account switch during refresh never overwrites new account`() {
        val store = MemoryStore(DropboxCredential("dbid:acc-1", "rt-1", DROPBOX_SCOPES))
        val client = FakeTokenClient()
        val refreshStarted = CountDownLatch(1)
        val allowRefreshReturn = CountDownLatch(1)
        client.refreshHandler = {
            refreshStarted.countDown()
            allowRefreshReturn.await(5, TimeUnit.SECONDS)
            DropboxTokenResponse("stale-at", 3_600, "stale-rt", "dbid:acc-1", DROPBOX_SCOPES)
        }
        client.exchangeHandler = { _, _, _ ->
            DropboxTokenResponse("acc2-at", 3_600, "acc2-rt", "dbid:acc-2", DROPBOX_SCOPES)
        }
        val manager = DropboxTokenManager(store, client)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val staleFuture = executor.submit<Throwable?> {
                try {
                    manager.token(null)
                    null
                } catch (e: Throwable) {
                    e
                }
            }
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
            assertEquals("dbid:acc-2", manager.completeAuth("code-2", "verifier-2", redirectUri))
            allowRefreshReturn.countDown()
            assertTrue(staleFuture.get(5, TimeUnit.SECONDS) is AccessLostException)
            assertEquals("dbid:acc-2", store.current?.accountId)
            assertEquals("acc2-rt", store.current?.refreshToken)
            assertEquals("acc2-at", manager.token(null))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `http token client uses pkce without secret and redacts sensitive errors`() {
        val seenRequests = CopyOnWriteArrayList<Pair<String, String>>()
        val mock = MockHttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange -> answer(exchange, seenRequests) }
            start()
        }
        server = mock
        val base = "http://127.0.0.1:${mock.address.port}"
        val client = HttpDropboxTokenClient(
            DropboxOAuthConfig("synthetic0test0key", redirectUri, "$base/auth", "$base/oauth2/token", "$base/2/auth/token/revoke"),
        )

        val exchanged = client.exchangeCode("secret-code", "secret-verifier", redirectUri)
        assertEquals("at-1", exchanged.accessToken)
        assertEquals("rt-1", exchanged.refreshToken)
        assertEquals("dbid:acc-1", exchanged.accountId)
        val exchangeBody = seenRequests[0].second
        assertTrue("code_verifier=secret-verifier" in exchangeBody)
        assertFalse("client_secret" in exchangeBody)

        client.revokeToken("at-1")
        assertEquals("/2/auth/token/revoke", seenRequests[1].first)
        assertEquals("null", seenRequests[1].second)

        val error = assertThrows(AccessLostException::class.java) { client.refreshToken("bad-rt-secret") }
        assertFalse(error.message.orEmpty().contains("bad-rt-secret"))
        assertFalse(error.message.orEmpty().contains("secret-code"))
        assertFalse(error.message.orEmpty().contains("dbid:acc-1"))
    }

    private fun answer(exchange: HttpExchange, seen: MutableList<Pair<String, String>>) {
        val body = exchange.requestBody.readBytes().decodeToString()
        seen += exchange.requestURI.path to body
        when (exchange.requestURI.path) {
            "/oauth2/token" -> {
                if ("grant_type=authorization_code" in body) {
                    val reply = """{"access_token":"at-1","expires_in":14400,"refresh_token":"rt-1","account_id":"dbid:acc-1","scope":"$DROPBOX_SCOPES"}"""
                    val bytes = reply.toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                } else {
                    val reply = """{"error":"invalid_grant","error_description":"bad-rt-secret dbid:acc-1"}"""
                    val bytes = reply.toByteArray()
                    exchange.sendResponseHeaders(400, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            "/2/auth/token/revoke" -> {
                assertEquals("Bearer at-1", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals("application/json", exchange.requestHeaders.getFirst("Content-Type"))
                exchange.sendResponseHeaders(200, -1)
            }
            else -> exchange.sendResponseHeaders(404, -1)
        }
        exchange.close()
    }
}
