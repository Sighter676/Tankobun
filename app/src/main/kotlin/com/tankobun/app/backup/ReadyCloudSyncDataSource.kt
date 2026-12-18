package com.tankobun.app.backup

import com.tankobun.app.AppContainer
import com.tankobun.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal data class ReadyCloudRemoteSnapshot(
    val payloadJson: String,
    val updatedAtEpochMillis: Long,
)

/**
 * ReadY cloud data is keyed by the AniList account verified by the Edge Function.
 * The AniList access token is only sent for identity verification and is never stored.
 */
internal class ReadyCloudSyncDataSource(
    private val container: AppContainer,
) {
    val isConfigured: Boolean
        get() = BuildConfig.READY_CLOUD_URL.isNotBlank() &&
            BuildConfig.READY_CLOUD_ANON_KEY.isNotBlank()

    suspend fun pull(accessToken: String): ReadyCloudRemoteSnapshot? =
        withContext(Dispatchers.IO) {
            checkConfigured()
            val response = execute(accessToken, JSONObject().put("operation", "pull"))
            if (!response.optBoolean("found", false)) return@withContext null
            val payload = response.optJSONObject("payload")
                ?: error("ReadY cloud returned an invalid settings backup")
            ReadyCloudRemoteSnapshot(
                payloadJson = payload.toString(),
                updatedAtEpochMillis = response.optLong("updatedAtEpochMillis", 0L).coerceAtLeast(1L),
            )
        }

    suspend fun push(accessToken: String, payloadJson: String): ReadyCloudRemoteSnapshot =
        withContext(Dispatchers.IO) {
            checkConfigured()
            require(payloadJson.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) {
                "ReadY cloud settings backup is too large"
            }
            val payload = JSONObject(payloadJson)
            check(payload.optString("type") == CLOUD_PAYLOAD_TYPE) {
                "Invalid ReadY cloud settings backup"
            }
            val response = execute(
                accessToken,
                JSONObject()
                    .put("operation", "push")
                    .put("payload", payload),
            )
            val savedPayload = response.optJSONObject("payload") ?: payload
            ReadyCloudRemoteSnapshot(
                payloadJson = savedPayload.toString(),
                updatedAtEpochMillis = response.optLong("updatedAtEpochMillis", 0L).coerceAtLeast(1L),
            )
        }

    private fun checkConfigured() {
        check(isConfigured) {
            "ReadY Cloud Sync is not configured yet. Add READY_CLOUD_URL and READY_CLOUD_ANON_KEY to the build."
        }
    }

    private fun execute(accessToken: String, body: JSONObject): JSONObject {
        val endpoint = BuildConfig.READY_CLOUD_URL.trimEnd('/') + "/functions/v1/ready-cloud-sync"
        val request = Request.Builder()
            .url(endpoint)
            .header("apikey", BuildConfig.READY_CLOUD_ANON_KEY)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        container.okHttpClient.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(responseBody) }
                .getOrElse { error("ReadY cloud returned an unreadable response (HTTP ${response.code})") }
            if (!response.isSuccessful || !json.optBoolean("ok", response.isSuccessful)) {
                val message = json.optString("error").takeIf { it.isNotBlank() }
                    ?: "ReadY cloud request failed (HTTP ${response.code})"
                error(message)
            }
            return json
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_PAYLOAD_BYTES = 2 * 1024 * 1024
        const val CLOUD_PAYLOAD_TYPE = "ready.cloud-settings"
    }
}
