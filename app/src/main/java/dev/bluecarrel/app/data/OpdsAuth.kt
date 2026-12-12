package dev.bluecarrel.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder

/**
 * Authentication for OPDS 1.0 + OAuth 2.0/2.1 (PKCE, Implicit, Password, Basic) client helpers.
 *
 * Implements discovery via HTTP 401 `application/opds-authentication+json` payloads,
 * RFC 5988 `Link` headers (`rel="http://opds-spec.org/auth/document"`), and feed-level
 * `authenticate` hints, enabling seamless sign-in for eBooks.com Bookshelf, Readino,
 * and library OPDS servers.
 */
object OpdsAuth {
    const val MIME_AUTH_DOC = "application/opds-authentication+json"
    const val REL_AUTH_DOC = "http://opds-spec.org/auth/document"

    /** Shared client identifier defined by Authentication for OPDS 1.0 §3.4.2. */
    const val SHARED_CLIENT_ID = "http://opds-spec.org/auth/client"
    /** Shared callback URI defined by Authentication for OPDS 1.0 §3.4.2. */
    const val SHARED_CALLBACK_URI = "opds://authorize/"
    /** Bluecarrel-specific callback URI for catalogs accepting custom app schemes. */
    const val APP_CALLBACK_URI = "bluecarrel://oauth/callback"

    enum class FlowType {
        OAUTH_PKCE,
        OAUTH_IMPLICIT,
        OAUTH_PASSWORD,
        BASIC,
    }

    data class AuthFlow(
        val type: FlowType,
        val rawType: String,
        val authenticateUrl: String? = null,
        val tokenUrl: String? = null,
        val refreshUrl: String? = null,
        val loginLabel: String = "Email or username",
        val passwordLabel: String = "Password",
        val clientId: String = "",
    )

    data class AuthDocument(
        val id: String,
        val title: String,
        val description: String = "",
        val flows: List<AuthFlow>,
        val registerUrl: String? = null,
        val helpUrl: String? = null,
    ) {
        /** Picks the strongest browser/OAuth flow first, then password grant, then Basic. */
        fun preferredFlow(): AuthFlow? =
            flows.firstOrNull { it.type == FlowType.OAUTH_PKCE }
                ?: flows.firstOrNull { it.type == FlowType.OAUTH_IMPLICIT }
                ?: flows.firstOrNull { it.type == FlowType.OAUTH_PASSWORD }
                ?: flows.firstOrNull { it.type == FlowType.BASIC }

        fun browserOAuthFlow(): AuthFlow? =
            flows.firstOrNull { it.type == FlowType.OAUTH_PKCE }
                ?: flows.firstOrNull { it.type == FlowType.OAUTH_IMPLICIT }

        fun credentialFlow(): AuthFlow? =
            flows.firstOrNull { it.type == FlowType.OAUTH_PASSWORD }
                ?: flows.firstOrNull { it.type == FlowType.BASIC }
    }

    data class TokenResult(
        val accessToken: String,
        val refreshToken: String = "",
        val tokenType: String = "bearer",
    )

    /** Raised by [GenericOpdsClient] when a feed or download requires OPDS authentication. */
    class AuthRequiredException(
        val document: AuthDocument,
        val failedUrl: String,
        val authDocUrl: String? = null,
    ) : IOException("Sign-in required for ${document.title.ifBlank { failedUrl }}")

    fun parseDocument(jsonText: String, baseUrl: String): AuthDocument? {
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val authArr = root.optJSONArray("authentication") ?: return null
        val id = root.optString("id").trim().ifBlank { baseUrl }
        val title = root.optString("title").trim().ifBlank { "Sign in" }
        val description = root.optString("description").trim()

        var registerUrl: String? = null
        var helpUrl: String? = null
        root.optJSONArray("links")?.let { links ->
            for (i in 0 until links.length()) {
                val l = links.optJSONObject(i) ?: continue
                val rels = extractRels(l)
                val href = resolveHref(baseUrl, l.optString("href")) ?: continue
                if ("register" in rels && registerUrl == null) registerUrl = href
                if ("help" in rels && helpUrl == null && href.startsWith("https://", ignoreCase = true)) helpUrl = href
            }
        }

        val flows = buildList {
            for (i in 0 until authArr.length()) {
                val obj = authArr.optJSONObject(i) ?: continue
                val rawType = obj.optString("type").trim()
                val lower = rawType.lowercase()
                var authenticateUrl: String? = null
                var tokenUrl: String? = null
                var refreshUrl: String? = null
                obj.optJSONArray("links")?.let { links ->
                    for (j in 0 until links.length()) {
                        val l = links.optJSONObject(j) ?: continue
                        val rels = extractRels(l)
                        val href = resolveHref(baseUrl, l.optString("href")) ?: continue
                        when {
                            "authenticate" in rels -> if (authenticateUrl == null) authenticateUrl = href
                            "token" in rels -> if (tokenUrl == null) tokenUrl = href
                            "refresh" in rels -> if (refreshUrl == null) refreshUrl = href
                        }
                    }
                }
                val labels = obj.optJSONObject("labels")
                val loginLabel = labels?.optString("login").orEmpty().ifBlank { "Email or username" }
                val passwordLabel = labels?.optString("password").orEmpty().ifBlank { "Password" }
                val clientId = obj.optString("client_id").trim()

                val flowType = when {
                    lower.contains("oauth") && (
                        lower.contains("code") || lower.contains("pkce") || tokenUrl != null
                        ) -> FlowType.OAUTH_PKCE
                    lower.contains("oauth/implicit") || lower.endsWith("/implicit") -> FlowType.OAUTH_IMPLICIT
                    lower.contains("oauth/password") || lower.endsWith("/password") -> FlowType.OAUTH_PASSWORD
                    lower.contains("/basic") || lower == "basic" -> FlowType.BASIC
                    else -> continue
                }

                if (flowType != FlowType.BASIC && authenticateUrl == null) continue
                add(
                    AuthFlow(
                        type = flowType,
                        rawType = rawType,
                        authenticateUrl = authenticateUrl,
                        tokenUrl = tokenUrl,
                        refreshUrl = refreshUrl ?: tokenUrl,
                        loginLabel = loginLabel,
                        passwordLabel = passwordLabel,
                        clientId = clientId,
                    )
                )
            }
        }
        if (flows.isEmpty()) return null
        return AuthDocument(
            id = id,
            title = title,
            description = description,
            flows = flows,
            registerUrl = registerUrl,
            helpUrl = helpUrl,
        )
    }

    /** Extracts `<url>; rel="http://opds-spec.org/auth/document"` from an HTTP `Link` header. */
    fun parseAuthDocLinkHeader(linkHeader: String?, baseUrl: String): String? {
        if (linkHeader.isNullOrBlank()) return null
        for (part in linkHeader.split(',')) {
            if (!part.contains(REL_AUTH_DOC, ignoreCase = true) &&
                !part.contains(MIME_AUTH_DOC, ignoreCase = true)
            ) continue
            val start = part.indexOf('<')
            val end = part.indexOf('>', start + 1)
            if (start >= 0 && end > start) {
                val raw = part.substring(start + 1, end).trim()
                val resolved = resolveHref(baseUrl, raw)
                if (resolved != null && HttpGuard.isHttps(resolved)) return resolved
            }
        }
        return null
    }

    /**
     * Builds the browser authorization URL for an OPDS OAuth flow (PKCE or Implicit),
     * preserving any pre-existing query parameters (such as `scope=bookshelf download`).
     */
    fun buildAuthorizationUrl(
        flow: AuthFlow,
        clientId: String,
        redirectUri: String,
        state: String,
        codeChallenge: String? = null,
    ): String {
        val base = flow.authenticateUrl ?: error("OPDS OAuth flow has no authenticate URL")
        val httpUrl = base.toHttpUrlOrNull() ?: error("Invalid OPDS authenticate URL: $base")
        val existingNames = httpUrl.queryParameterNames
        val b = httpUrl.newBuilder()
        if ("response_type" !in existingNames) {
            b.addQueryParameter(
                "response_type",
                if (flow.type == FlowType.OAUTH_PKCE) "code" else "token",
            )
        }
        if ("client_id" !in existingNames) {
            b.addQueryParameter("client_id", clientId.ifBlank { SHARED_CLIENT_ID })
        }
        if ("redirect_uri" !in existingNames) {
            b.addQueryParameter("redirect_uri", redirectUri)
        }
        if ("state" !in existingNames && state.isNotBlank()) {
            b.addQueryParameter("state", state)
        }
        if (flow.type == FlowType.OAUTH_PKCE && !codeChallenge.isNullOrBlank()) {
            if ("code_challenge" !in existingNames) b.addQueryParameter("code_challenge", codeChallenge)
            if ("code_challenge_method" !in existingNames) b.addQueryParameter("code_challenge_method", "S256")
        }
        return b.build().toString()
    }

    /**
     * Parses both query parameters (`?access_token=...&state=...`) and URL fragment parameters
     * (`#access_token=...&token_type=bearer`) from an OAuth redirect callback URI.
     */
    fun parseCallbackParams(rawUri: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val uri = runCatching { URI(rawUri) }.getOrNull() ?: return out
        fun parsePairs(encoded: String?) {
            if (encoded.isNullOrBlank()) return
            for (pair in encoded.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
                val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
                out[k] = v
            }
        }
        parsePairs(uri.rawQuery)
        parsePairs(uri.rawFragment)
        return out
    }

    /** Fetches an OPDS Authentication Document directly from [url]. */
    suspend fun fetchAuthDocument(http: OkHttpClient, url: String): AuthDocument = withContext(Dispatchers.IO) {
        if (!HttpGuard.isHttps(url)) error("OPDS authentication URL must use https://")
        val req = Request.Builder()
            .url(url)
            .header("Accept", "$MIME_AUTH_DOC, application/json")
            .header("User-Agent", "Bluecarrel/1.0")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val text = HttpGuard.string(resp, 256 * 1024, "OPDS auth document")
            parseDocument(text, url) ?: error("Invalid OPDS authentication document (${resp.code})")
        }
    }

    /** Exchanges an OAuth 2.0 Authorization Code + PKCE verifier for access/refresh tokens. */
    suspend fun exchangeAuthorizationCode(
        http: OkHttpClient,
        tokenUrl: String,
        clientId: String,
        redirectUri: String,
        code: String,
        codeVerifier: String,
    ): TokenResult = withContext(Dispatchers.IO) {
        if (!HttpGuard.isHttps(tokenUrl)) error("OPDS token endpoint must use https://")
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId.ifBlank { SHARED_CLIENT_ID })
            .add("redirect_uri", redirectUri)
            .add("code", code)
            .add("code_verifier", codeVerifier)
            .build()
        postTokenRequest(http, tokenUrl, form)
    }

    /** Exchanges username & password via OAuth 2.0 Resource Owner Password Credentials Grant. */
    suspend fun exchangePasswordGrant(
        http: OkHttpClient,
        tokenUrl: String,
        clientId: String,
        username: String,
        password: String,
    ): TokenResult = withContext(Dispatchers.IO) {
        if (!HttpGuard.isHttps(tokenUrl)) error("OPDS token endpoint must use https://")
        val form = FormBody.Builder()
            .add("grant_type", "password")
            .add("client_id", clientId.ifBlank { SHARED_CLIENT_ID })
            .add("username", username)
            .add("password", password)
            .build()
        postTokenRequest(http, tokenUrl, form)
    }

    /** Refreshes an expired OPDS OAuth access token using a stored refresh token. */
    suspend fun refreshAccessToken(
        http: OkHttpClient,
        refreshUrl: String,
        clientId: String,
        refreshToken: String,
    ): TokenResult = withContext(Dispatchers.IO) {
        if (!HttpGuard.isHttps(refreshUrl)) error("OPDS refresh endpoint must use https://")
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId.ifBlank { SHARED_CLIENT_ID })
            .add("refresh_token", refreshToken)
            .build()
        postTokenRequest(http, refreshUrl, form)
    }

    private fun postTokenRequest(http: OkHttpClient, url: String, form: FormBody): TokenResult {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Bluecarrel/1.0")
            .post(form)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = HttpGuard.string(resp, 128 * 1024, "OPDS token")
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    val o = JSONObject(body)
                    o.optString("error_description").ifBlank { o.optString("error") }
                }.getOrDefault("")
                error(errMsg.ifBlank { "OPDS sign-in failed (HTTP ${resp.code})" })
            }
            val obj = JSONObject(body)
            val access = obj.optString("access_token").trim()
            if (access.isEmpty()) error("OPDS token response missing access_token")
            return TokenResult(
                accessToken = access,
                refreshToken = obj.optString("refresh_token").trim(),
                tokenType = obj.optString("token_type", "bearer").trim().ifBlank { "bearer" },
            )
        }
    }

    private fun extractRels(link: JSONObject): List<String> {
        val raw = link.opt("rel") ?: return emptyList()
        return when (raw) {
            is String -> listOf(raw.lowercase())
            is JSONArray -> (0 until raw.length()).mapNotNull { idx ->
                raw.optString(idx).takeIf { it.isNotBlank() }?.lowercase()
            }
            else -> emptyList()
        }
    }

    private fun resolveHref(baseUrl: String, href: String?): String? {
        val raw = href?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching { URI(baseUrl).resolve(raw).toString() }.getOrNull() ?: raw
    }
}
