package com.cloudyte.app.api

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.UserManager
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.cloudyte.app.BuildConfig
import com.cloudyte.app.core.network.RequestCorrelationInterceptor
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.security.GeneralSecurityException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

object ApiClient {
    private const val TOKEN_KEY = "auth_token"
    private const val SERVER_URL_KEY = "custom_server_url"
    private const val SECURE_PREFS_NAME = "cloudyte_secure_prefs"
    private const val CONFIG_PREFS_NAME = "cloudyte_server_config"
    private const val UNCONFIGURED_RETROFIT_BASE_URL = "https://localhost.invalid"

    @Volatile
    var API_BASE_URL: String = ""
        private set

    private val _baseUrlFlow = MutableStateFlow("")
    val baseUrlFlow: StateFlow<String> = _baseUrlFlow.asStateFlow()

    fun isServerConfigured(): Boolean = API_BASE_URL.isNotBlank()

    private val _sessionExpiredEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val sessionExpiredEvents: SharedFlow<Unit> = _sessionExpiredEvents.asSharedFlow()

    private var lastHttpCache: Cache? = null

    private val knownConfiguredHosts = java.util.concurrent.CopyOnWriteArraySet<String>()

    private fun currentApiHost(): String =
        API_BASE_URL.toHttpUrlOrNull()?.host.orEmpty()

    private fun effectiveRetrofitBaseUrl(): String =
        API_BASE_URL.takeIf { it.isNotBlank() }?.let { "$it/" } ?: "$UNCONFIGURED_RETROFIT_BASE_URL/"

    private val dynamicBaseUrlInterceptor = Interceptor { chain ->
        val request = chain.request()
        val reqHostLower = request.url.host.lowercase()
        if (!isServerConfigured() && reqHostLower == "localhost.invalid") {
            throw IOException("Server URL is not configured. Please enter your server address.")
        }
        val targetBase = API_BASE_URL.toHttpUrlOrNull()
        val isOwnApiRequest = reqHostLower in knownConfiguredHosts
        if (targetBase != null && isOwnApiRequest &&
            (request.url.scheme != targetBase.scheme ||
                !request.url.host.equals(targetBase.host, ignoreCase = true) ||
                request.url.port != targetBase.port)
        ) {
            val rewrittenUrl = request.url.newBuilder()
                .scheme(targetBase.scheme)
                .host(targetBase.host)
                .port(targetBase.port)
                .build()
            chain.proceed(request.newBuilder().url(rewrittenUrl).build())
        } else {
            chain.proceed(request)
        }
    }

    private val querySecretRegex = Regex("""(?i)([?&](?:token|sig|access_token|refresh_token|password|passphrase|secret|api_key)=)([^&\s]+)""")

    private var sharedPreferences: SharedPreferences? = null

    @Volatile
    private var inMemoryToken: String? = null

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var storageInitialized: Boolean = false

    @Volatile
    private var initDeferred: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private fun isUserUnlocked(context: Context): Boolean {
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
        return userManager?.isUserUnlocked ?: true
    }

    private fun ensureStorageInitializedIfUnlocked() {
        if (storageInitialized) return
        val ctx = appContextRef ?: return
        if (isUserUnlocked(ctx)) {
            init(ctx)
        }
    }

    private data class CachedMediaLink(
        val url: String,
        val expiresAtMs: Long
    )

    private const val MAX_SIGNED_MEDIA_CACHE_ENTRIES = 256

    private val signedMediaCache = java.util.concurrent.ConcurrentHashMap<String, CachedMediaLink>()

    fun saveToken(token: String?, persist: Boolean = true) {
        ensureStorageInitializedIfUnlocked()
        inMemoryToken = token
        if (token.isNullOrBlank()) {
            signedMediaCache.clear()
        }
        sharedPreferences?.edit()?.apply {
            if (token.isNullOrBlank() || !persist) {
                remove(TOKEN_KEY)
            } else {
                putString(TOKEN_KEY, token)
            }
            apply()
        }
    }

    fun getToken(): String? {
        ensureStorageInitializedIfUnlocked()
        return inMemoryToken ?: sharedPreferences?.getString(TOKEN_KEY, null)
    }

    suspend fun awaitInitialized() {
        initDeferred?.await()
        ensureStorageInitializedIfUnlocked()
    }

    fun normalizeServerUrl(raw: String): Result<String> {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return Result.success("")
        }
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val parsed = withScheme.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("Enter a valid server URL (e.g. https://drive.example.com)"))
        val normalized = "${parsed.scheme}://${parsed.host}" +
            (if ((parsed.scheme == "https" && parsed.port != 443) || (parsed.scheme == "http" && parsed.port != 80)) ":${parsed.port}" else "") +
            parsed.encodedPath.trimEnd('/')
        return Result.success(normalized)
    }

    @Synchronized
    fun setBaseUrl(context: Context, rawUrl: String?): Result<String> {
        val appContext = context.applicationContext
        appContextRef = appContext
        val target = if (rawUrl.isNullOrBlank()) {
            Result.success("")
        } else {
            normalizeServerUrl(rawUrl)
        }
        val normalized = target.getOrElse { return Result.failure(it) }
        if (isUserUnlocked(appContext)) {
            val prefs = appContext.getSharedPreferences(CONFIG_PREFS_NAME, Context.MODE_PRIVATE)
            if (normalized.isEmpty()) {
                prefs.edit().remove(SERVER_URL_KEY).apply()
            } else {
                prefs.edit().putString(SERVER_URL_KEY, normalized).apply()
            }
        }
        if (API_BASE_URL != normalized) {
            normalized.toHttpUrlOrNull()?.host?.lowercase()?.let { knownConfiguredHosts.add(it) }
            API_BASE_URL = normalized
            _baseUrlFlow.value = normalized
            signedMediaCache.clear()
            rebuildRetrofitClient()
        }
        return Result.success(normalized)
    }

    private fun rebuildRetrofitClient(attachCache: Cache? = null) {
        if (attachCache != null && okHttpClient.cache == null) {
            okHttpClient = okHttpClient.newBuilder()
                .cache(attachCache)
                .build()
        } else {
            evictIdleConnections()
        }
        retrofit = Retrofit.Builder()
            .baseUrl(effectiveRetrofitBaseUrl())
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
        delegateApiService = retrofit.create(CloudyteApi::class.java)
    }

    private fun isPublicOrTicketPath(path: String): Boolean {
        return path == "/api/login" ||
            path == "/api/register" ||
            path == "/healthz" ||
            path == "/readyz" ||
            path == "/api/public/settings" ||
            path.startsWith("/api/download/ticket/")
    }

    private val authInterceptor = Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val requestBuilder = request.newBuilder()
        val token = getToken()
        val baseAllowsHttp = API_BASE_URL.startsWith("http://", ignoreCase = true)
        val isTrustedOrigin = (request.url.isHttps || baseAllowsHttp) &&
            request.url.host.equals(currentApiHost(), ignoreCase = true)
        val attachBearer = isTrustedOrigin && !token.isNullOrEmpty() && !isPublicOrTicketPath(path)
        if (attachBearer) {
            requestBuilder.header("Authorization", "Bearer $token")
        }
        val response = chain.proceed(requestBuilder.build())
        if (response.code == 401 && attachBearer && path != "/api/logout") {
            // Only expire session if the rejected token is still the active session token.
            if (getToken() == token) {
                saveToken(null)
                _sessionExpiredEvents.tryEmit(Unit)
            }
        }
        response
    }

    fun parseErrorEnvelope(errorBody: String?, statusCode: Int, isRegister: Boolean = false): ParsedApiError {
        var parsedCode: String? = null
        var parsedRequestId: String? = null
        var parsedRetryable: Boolean? = null
        if (!errorBody.isNullOrBlank()) {
            try {
                val json = org.json.JSONObject(errorBody)
                parsedCode = json.optString("code").takeIf { it.isNotBlank() }
                parsedRequestId = json.optString("requestId").takeIf { it.isNotBlank() }
                if (json.has("retryable") && !json.isNull("retryable")) {
                    parsedRetryable = json.optBoolean("retryable")
                }
                val nestedErrObj = json.optJSONObject("error")
                if (parsedCode == null && nestedErrObj != null) {
                    parsedCode = nestedErrObj.optString("code").takeIf { it.isNotBlank() }
                }
                val nestedErrMsg = nestedErrObj?.let { obj ->
                    obj.optString("message").takeIf { it.isNotBlank() }
                        ?: obj.optJSONArray("errors")?.optJSONObject(0)?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: obj.optString("error_description").takeIf { it.isNotBlank() }
                }
                val topLevelErr = if (nestedErrObj == null) {
                    json.optString("error").takeIf { it.isNotBlank() && !it.trimStart().startsWith("{") }
                } else null
                val err = nestedErrMsg
                    ?: topLevelErr
                    ?: json.optString("message").takeIf { it.isNotBlank() }
                    ?: json.optString("msg").takeIf { it.isNotBlank() }
                    ?: json.optJSONArray("errors")?.optJSONObject(0)?.optString("message")?.takeIf { it.isNotBlank() }
                if (!err.isNullOrBlank()) {
                    return ParsedApiError(
                        message = err,
                        code = parsedCode,
                        requestId = parsedRequestId,
                        retryable = parsedRetryable
                    )
                }
            } catch (_: Exception) {
                if (errorBody.length < 150 && !errorBody.contains("<html", ignoreCase = true) && !errorBody.trimStart().startsWith("{")) {
                    return ParsedApiError(message = errorBody.trim())
                }
            }
        }
        val fallbackMessage = when (statusCode) {
            401 -> if (isRegister) "Registration unauthorized. Please try a different username." else "Session expired or unauthorized. Please sign in again."
            400 -> "Invalid request (HTTP 400). Please check and try again."
            403 -> "Access denied by cloud provider (HTTP 403)."
            404 -> "File or resource not found (HTTP 404)."
            409 -> "Conflict occurred (HTTP 409). Please try again."
            416 -> "Download range mismatch (HTTP 416). Restarting from beginning."
            429 -> "Rate limited by provider (HTTP 429). Retrying shortly."
            507 -> "Insufficient temporary server storage (HTTP 507). Please try again later."
            500, 502, 503 -> "Server is temporarily unavailable. Please try again in a moment."
            else -> "Request failed (HTTP $statusCode). Please try again."
        }
        return ParsedApiError(
            message = fallbackMessage,
            code = parsedCode,
            requestId = parsedRequestId,
            retryable = parsedRetryable
        )
    }

    fun parseError(errorBody: String?, statusCode: Int, isRegister: Boolean = false): String {
        return parseErrorEnvelope(errorBody, statusCode, isRegister).message
    }

    private fun redactUrlSecrets(message: String): String {
        return querySecretRegex.replace(message) { "${it.groupValues[1]}[REDACTED]" }
    }

    private val loggingInterceptor = HttpLoggingInterceptor { message ->
        Log.d("OkHttp", redactUrlSecrets(message))
    }.apply {
        level = if (BuildConfig.DEBUG) HttpLoggingInterceptor.Level.BASIC else HttpLoggingInterceptor.Level.NONE
        redactHeader("Authorization")
        redactHeader("Cookie")
    }

    fun setDebugLogging(enabled: Boolean) {
        loggingInterceptor.level = if (enabled || BuildConfig.DEBUG) {
            HttpLoggingInterceptor.Level.BASIC
        } else {
            HttpLoggingInterceptor.Level.NONE
        }
    }

    private fun createClient(cache: Cache? = null): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        val builder = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .addInterceptor(dynamicBaseUrlInterceptor)
            .addInterceptor(RequestCorrelationInterceptor())
            .addInterceptor(authInterceptor)
            .addInterceptor(loggingInterceptor)
        if (cache != null) {
            builder.cache(cache)
        }
        return builder.build()
    }

    @Volatile
    var okHttpClient: OkHttpClient = createClient()
        private set

    val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    @Volatile
    private var retrofit: Retrofit = Retrofit.Builder()
        .baseUrl(effectiveRetrofitBaseUrl())
        .client(okHttpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()

    @Volatile
    private var delegateApiService: CloudyteApi = retrofit.create(CloudyteApi::class.java)

    /**
     * Stable proxy that always delegates to the active [delegateApiService] so repositories
     * and ViewModels holding a reference stay synced across `init()` and `setBaseUrl()` updates.
     */
    val apiService: CloudyteApi = Proxy.newProxyInstance(
        CloudyteApi::class.java.classLoader,
        arrayOf(CloudyteApi::class.java)
    ) { _, method, args ->
        try {
            val target = delegateApiService
            if (args == null) {
                method.invoke(target)
            } else {
                method.invoke(target, *args)
            }
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    } as CloudyteApi

    private fun openEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun initAsync(
        context: Context,
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
    ) {
        val appContext = context.applicationContext
        appContextRef = appContext
        val deferred = kotlinx.coroutines.CompletableDeferred<Unit>()
        initDeferred = deferred
        kotlinx.coroutines.CoroutineScope(scope.coroutineContext).launch(dispatcher) {
            try {
                init(appContext)
            } finally {
                deferred.complete(Unit)
            }
        }
    }

    @Synchronized
    fun init(context: Context) {
        val appContext = context.applicationContext
        appContextRef = appContext

        // Never access or reset credential-encrypted storage while the device is in Direct Boot (locked).
        if (!isUserUnlocked(appContext)) {
            Log.w("ApiClient", "User storage is locked; deferring ApiClient initialization until unlock")
            initDeferred?.complete(Unit)
            return
        }

        // Remove any legacy plaintext fallback token file so tokens never persist unencrypted on disk
        runCatching { appContext.deleteSharedPreferences("cloudyte_secure_fallback") }

        // Restore custom server URL if configured; remain empty if not configured
        val savedServerUrl = runCatching {
            appContext
                .getSharedPreferences(CONFIG_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(SERVER_URL_KEY, null)
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
        val resolvedBaseUrl = savedServerUrl?.let { normalizeServerUrl(it).getOrNull() }.orEmpty()
        resolvedBaseUrl.toHttpUrlOrNull()?.host?.lowercase()?.let { knownConfiguredHosts.add(it) }
        API_BASE_URL = resolvedBaseUrl
        _baseUrlFlow.value = resolvedBaseUrl

        if (sharedPreferences == null) {
            sharedPreferences = try {
                val secure = openEncryptedPrefs(appContext)
                val legacy = appContext.getSharedPreferences("cloudyte_prefs", Context.MODE_PRIVATE)
                if (secure.getString(TOKEN_KEY, null).isNullOrBlank()) {
                    legacy.getString(TOKEN_KEY, null)?.let { secure.edit().putString(TOKEN_KEY, it).apply() }
                }
                legacy.edit().remove(TOKEN_KEY).apply()
                secure
            } catch (e: GeneralSecurityException) {
                if (isUserUnlocked(appContext)) {
                    Log.w("ApiClient", "Encrypted token storage corrupted; resetting encrypted preferences", e)
                    runCatching { appContext.deleteSharedPreferences(SECURE_PREFS_NAME) }
                    try {
                        openEncryptedPrefs(appContext)
                    } catch (retryErr: Exception) {
                        Log.e("ApiClient", "Encrypted token storage unavailable; holding session token in memory only", retryErr)
                        null
                    }
                } else {
                    Log.w("ApiClient", "User locked during encrypted storage open; preserving existing token file", e)
                    null
                }
            } catch (e: Exception) {
                Log.w("ApiClient", "Unable to open encrypted token storage; preserving existing token file", e)
                null
            }
        }
        inMemoryToken = inMemoryToken ?: sharedPreferences?.getString(TOKEN_KEY, null)
        storageInitialized = sharedPreferences != null || isUserUnlocked(appContext)
        if (lastHttpCache == null) {
            lastHttpCache = Cache(File(appContext.cacheDir, "http"), 50L * 1024 * 1024)
        }
        rebuildRetrofitClient(attachCache = lastHttpCache)
        initDeferred?.complete(Unit)
    }

    /**
     * Drops idle pooled sockets when the active network route changes or when resuming from sleep
     * so subsequent API calls open fresh connections without stalling on half-closed sockets.
     */
    fun evictIdleConnections() {
        runCatching { okHttpClient.connectionPool.evictAll() }
    }

    fun getThumbUrl(accountId: String, fileId: String, size: Int = 256): String {
        val account = Uri.encode(accountId)
        val file = Uri.encode(fileId)
        return "$API_BASE_URL/api/thumb/$account/$file?s=${size.coerceIn(64, 512)}"
    }

    fun getCleanDownloadUrl(accountId: String, fileId: String, preview: Boolean = false): String {
        val base = "$API_BASE_URL/api/download/${Uri.encode(accountId)}/${Uri.encode(fileId)}"
        return if (preview) "$base?preview=1" else base
    }

    fun getFileUrl(accountId: String, fileId: String, preview: Boolean = false): String {
        return getCleanDownloadUrl(accountId, fileId, preview)
    }

    /**
     * Resolves a 10-minute signed media URL (`GET /api/media-link/:accountId/:fileId`) bound to
     * the exact account and file, caching valid links in memory and falling back to
     * [getCleanDownloadUrl] if offline or unsupported.
     */
    suspend fun resolveSignedMediaUrl(
        accountId: String,
        fileId: String,
        preview: Boolean = true,
        api: CloudyteApi = apiService,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        if (accountId.isBlank() || fileId.isBlank()) {
            return getCleanDownloadUrl(accountId, fileId, preview)
        }
        val key = "$accountId:$fileId:${if (preview) 1 else 0}"
        val cached = signedMediaCache[key]
        if (cached != null && cached.expiresAtMs > nowMs + 30_000L) {
            return cached.url
        }
        val fetched = runCatching {
            val response = api.getMediaLink(accountId, fileId)
            val body = response.body()
            if (response.isSuccessful && body != null && body.url.isNotBlank()) {
                val resolvedUrl = when {
                    body.url.startsWith("http://", ignoreCase = true) ||
                        body.url.startsWith("https://", ignoreCase = true) -> body.url
                    body.url.startsWith("/") -> "$API_BASE_URL${body.url}"
                    else -> "$API_BASE_URL/${body.url}"
                }
                val expiry = if (body.expiresAt > nowMs) body.expiresAt else (nowMs + 9 * 60 * 1000L)
                if (signedMediaCache.size >= MAX_SIGNED_MEDIA_CACHE_ENTRIES) {
                    signedMediaCache.entries.removeIf { it.value.expiresAtMs <= nowMs + 30_000L }
                    if (signedMediaCache.size >= MAX_SIGNED_MEDIA_CACHE_ENTRIES) {
                        val oldestKey = signedMediaCache.entries.minByOrNull { it.value.expiresAtMs }?.key
                        if (oldestKey != null) signedMediaCache.remove(oldestKey)
                    }
                }
                signedMediaCache[key] = CachedMediaLink(resolvedUrl, expiry)
                resolvedUrl
            } else {
                null
            }
        }.getOrNull()
        return fetched ?: getCleanDownloadUrl(accountId, fileId, preview)
    }

    fun getTicketDownloadUrl(ticket: String): String {
        return "$API_BASE_URL/api/download/ticket/${Uri.encode(ticket)}"
    }

    suspend fun createDownloadTicket(
        accountId: String,
        fileId: String,
        singleUse: Boolean = false,
        ttlSeconds: Int = 3600,
        api: CloudyteApi = apiService
    ): Response<DownloadTicketResponse> {
        return api.createDownloadTicket(
            DownloadTicketRequest(
                accountId = accountId,
                fileId = fileId,
                singleUse = singleUse,
                ttlSeconds = ttlSeconds
            )
        )
    }
}
