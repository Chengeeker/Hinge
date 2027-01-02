package com.hinge.office

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.net.URI
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class RelayDeploymentResult(
    val endpoint: String,
    val adminToken: String,
    val encryptionKey: String,
    val workerName: String,
    val bucketName: String,
)

internal object RelayDeploymentHelpers {
    private val accountRegex = Regex("^[0-9a-fA-F]{32}$")
    private val tokenRegex = Regex("^[a-zA-Z0-9_.~-]{16,256}$")
    private val workerNameRegex = Regex("^hinge-relay-[0-9a-f]{16}$")
    private val subdomainRegex = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")

    fun normalizeAccountId(input: String): String {
        var id = input.trim()
        runCatching {
            val uri = URI(id)
            if (uri.scheme == "https" && uri.port == -1 && uri.host == "dash.cloudflare.com" && uri.userInfo == null) {
                id = uri.path.split('/').getOrNull(1).orEmpty()
            }
        }
        require(accountRegex.matches(id)) { "请粘贴 Cloudflare 的 32 位账户 ID，或进入该账户后复制控制台网址。" }
        return id.lowercase()
    }

    fun validateApiToken(token: String): String {
        val clean = token.trim()
        require(tokenRegex.matches(clean)) { "请使用授权目标账户 Workers Scripts 与 R2 Storage 编辑权限的 API 令牌。" }
        return clean
    }

    fun extractManagedWorkerName(endpoint: String?): String? {
        if (endpoint.isNullOrBlank()) return null
        val host = runCatching { URI(endpoint.trim()).host }.getOrNull() ?: return null
        val label = host.substringBefore('.')
        return label.takeIf { workerNameRegex.matches(it) }
    }

    fun isValidSubdomain(subdomain: String?): Boolean =
        !subdomain.isNullOrBlank() && subdomainRegex.matches(subdomain)
}

internal object CloudflareDeployCredentialStore {
    private const val PREFS = "cloud_relay_deploy"
    private const val ALIAS = "hinge_cf_deploy_token_v1"
    private const val KEY_ACCOUNT = "account_id"
    private const val KEY_TOKEN = "api_token_enc"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun save(context: Context, accountId: String, apiToken: String) {
        val normalized = RelayDeploymentHelpers.normalizeAccountId(accountId)
        val secret = key(create = true)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        val sealed = cipher.iv + cipher.doFinal(apiToken.trim().toByteArray(Charsets.UTF_8))
        prefs(context).edit()
            .putString(KEY_ACCOUNT, normalized)
            .putString(KEY_TOKEN, Base64.encodeToString(sealed, Base64.NO_WRAP))
            .apply()
    }

    fun load(context: Context): Pair<String, String> {
        val store = prefs(context)
        val accountId = store.getString(KEY_ACCOUNT, "").orEmpty()
        val encoded = store.getString(KEY_TOKEN, "").orEmpty()
        if (encoded.isBlank()) return accountId to ""
        val token = runCatching {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            require(bytes.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, bytes, 0, 12))
            String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
        return accountId to token
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}

internal class CloudflareRelayDeployer {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private val random = SecureRandom()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val moduleType = "application/javascript+module".toMediaType()

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun loadWorkerBundle(context: Context): ByteArray =
        context.assets.open("hinge-relay-worker.mjs").use { it.readBytes() }

    private fun call(
        method: String,
        account: String,
        path: String,
        token: String,
        body: RequestBody? = null,
        allowNotFound: Boolean = false,
    ): JSONObject? {
        val url = "https://api.cloudflare.com/client/v4/accounts/$account/$path"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .method(method, body)
            .build()
        http.newCall(req).execute().use { res ->
            if (res.code == 401 || res.code == 403) {
                error("请检查账户 ID、令牌有效期，以及是否授予 Workers Scripts 编辑和 R2 Storage 编辑权限。")
            }
            if (res.code == 429) error("Cloudflare 请求次数受限，请稍后重试。")
            if (res.code == 404 && allowNotFound) return null
            if (!res.isSuccessful) error("Cloudflare 拒绝了请求（HTTP ${res.code}）。请检查权限、R2 是否已开通及免费额度。")
            val text = res.body?.string().orEmpty()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: error("Cloudflare 返回内容无效。")
            if (root.optBoolean("success") != true) error("Cloudflare 未完成请求，请核对账户权限和 R2 服务状态。")
            return root.optJSONObject("result")
        }
    }

    suspend fun upgrade(
        context: Context,
        accountIdOrUrl: String,
        apiToken: String,
        workerName: String,
        onProgress: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val account = RelayDeploymentHelpers.normalizeAccountId(accountIdOrUrl)
        val token = RelayDeploymentHelpers.validateApiToken(apiToken)
        require(RelayDeploymentHelpers.extractManagedWorkerName("https://$workerName.x.workers.dev") == workerName) {
            "当前地址不是一键部署创建的 Worker，请使用新建或手动升级。"
        }
        onProgress("正在原地升级 Worker（$workerName）到统一最新版…")
        val metadata = JSONObject()
            .put("main_module", "hinge-relay-worker.mjs")
            .put("compatibility_date", "2026-09-22")
            .put("compatibility_flags", JSONArray().put("nodejs_compat"))
            .put("keep_bindings", JSONArray().put("secret_text").put("plain_text").put("r2_bucket").put("durable_object_namespace"))
            .put(
                "bindings",
                JSONArray()
                    .put(JSONObject().put("name", "BUCKET").put("type", "r2_bucket").put("bucket_name", workerName))
                    .put(JSONObject().put("name", "HUB").put("type", "durable_object_namespace").put("class_name", "HingeRelayHub")),
            )
            .toString()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("metadata", null, metadata.toRequestBody(jsonType))
            .addFormDataPart("hinge-relay-worker.mjs", "hinge-relay-worker.mjs", loadWorkerBundle(context).toRequestBody(moduleType))
            .build()
        call("PUT", account, "workers/scripts/$workerName", token, body)
        onProgress("升级完成，原地址、R2 数据、加密密钥和已注册设备均已保留。")
    }

    suspend fun deploy(
        context: Context,
        accountIdOrUrl: String,
        apiToken: String,
        onProgress: (String) -> Unit,
    ): RelayDeploymentResult = withContext(Dispatchers.IO) {
        val account = RelayDeploymentHelpers.normalizeAccountId(accountIdOrUrl)
        val token = RelayDeploymentHelpers.validateApiToken(apiToken)
        val name = "hinge-relay-${randomHex(8)}"
        val bucketName = name
        var bucketCreated = false
        var workerSubmitted = false
        try {
            onProgress("正在检查 Cloudflare 账户与 workers.dev 子域名…")
            val subObj = call("GET", account, "workers/subdomain", token)
            val subdomain = subObj?.optString("subdomain")
            check(RelayDeploymentHelpers.isValidSubdomain(subdomain)) { "请先在 Cloudflare Workers 控制台启用 workers.dev 子域名。" }

            val existingScript = call("GET", account, "workers/scripts/$name/settings", token, allowNotFound = true)
            check(existingScript == null) { "随机生成的 Worker 名称已存在，未覆盖原服务，请重试。" }

            onProgress("正在创建私有 R2 存储桶…")
            val existingBucket = call("GET", account, "r2/buckets/$bucketName", token, allowNotFound = true)
            if (existingBucket == null) {
                call("POST", account, "r2/buckets", token, JSONObject().put("name", bucketName).toString().toRequestBody(jsonType))
                bucketCreated = true
            }

            val adminToken = randomHex(32)
            val encryptionKey = RelayCrypto.encode(ByteArray(32).also { random.nextBytes(it) })

            onProgress("正在部署统一 Hinge Relay 3.3 服务…")
            val metadata = JSONObject()
                .put("main_module", "hinge-relay-worker.mjs")
                .put("compatibility_date", "2026-09-22")
                .put("compatibility_flags", JSONArray().put("nodejs_compat"))
                .put(
                    "bindings",
                    JSONArray()
                        .put(JSONObject().put("name", "BUCKET").put("type", "r2_bucket").put("bucket_name", bucketName))
                        .put(JSONObject().put("name", "HUB").put("type", "durable_object_namespace").put("class_name", "HingeRelayHub"))
                        .put(JSONObject().put("name", "RELAY_ADMIN_TOKEN").put("type", "secret_text").put("text", adminToken))
                        .put(JSONObject().put("name", "DEFAULT_TTL_HOURS").put("type", "plain_text").put("text", "168")),
                )
                .put(
                    "migrations",
                    JSONObject()
                        .put("new_tag", "v1")
                        .put("steps", JSONArray().put(JSONObject().put("new_sqlite_classes", JSONArray().put("HingeRelayHub")))),
                )
                .toString()
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("metadata", null, metadata.toRequestBody(jsonType))
                .addFormDataPart("hinge-relay-worker.mjs", "hinge-relay-worker.mjs", loadWorkerBundle(context).toRequestBody(moduleType))
                .build()
            workerSubmitted = true
            call("PUT", account, "workers/scripts/$name", token, body)

            onProgress("正在配置每小时过期清理任务…")
            call("PUT", account, "workers/scripts/$name/schedules", token, JSONArray().put(JSONObject().put("cron", "17 * * * *")).toString().toRequestBody(jsonType))

            onProgress("正在启用 workers.dev 地址…")
            val state = call("POST", account, "workers/scripts/$name/subdomain", token, JSONObject().put("enabled", true).put("previews_enabled", false).toString().toRequestBody(jsonType))
            check(state?.optBoolean("enabled") == true) { "Cloudflare 未启用 workers.dev。" }

            RelayDeploymentResult("https://$name.$subdomain.workers.dev", adminToken, encryptionKey, name, bucketName)
        } catch (e: Exception) {
            if (workerSubmitted || bucketCreated) {
                val list = buildList {
                    if (workerSubmitted) add("Worker $name")
                    if (bucketCreated) add("R2 $bucketName")
                }.joinToString(" / ")
                throw IOException("${e.message ?: "部署失败"} 请在控制台检查 $list。", e)
            }
            throw e
        }
    }
}
