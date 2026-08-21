package com.arflix.tv.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.arflix.tv.domain.model.PreshowIntroDef
import com.arflix.tv.domain.model.PreshowRemoteConfig
import com.arflix.tv.util.AppLogger
import com.arflix.tv.util.Constants
import com.arflix.tv.util.settingsDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

@Singleton
class PreshowConfigRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient
) {
    suspend fun getConfig(forceRefresh: Boolean = false): PreshowRemoteConfig {
        return try {
            val prefs = context.settingsDataStore.data.first()
            val cachedJson = prefs[CONFIG_CACHE_KEY]
            val fetchedAt = prefs[CONFIG_FETCHED_AT_KEY] ?: 0L
            val now = System.currentTimeMillis()

            if (!forceRefresh && !cachedJson.isNullOrBlank() && now - fetchedAt < CACHE_TTL_MS) {
                parseConfig(cachedJson)?.let { return it }
            }

            val fetched = fetchConfig(Constants.PRESHOW_CONFIG_URL)
                ?: fetchConfig(Constants.PRESHOW_CONFIG_FALLBACK_URL)

            if (fetched != null) {
                persistCache(fetched, now)
                fetched
            } else {
                cachedJson?.let { parseConfig(it) } ?: PreshowRemoteConfig()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.recordException(
                throwable = e,
                context = mapOf(
                    "error_area" to "PreshowConfigRepository",
                    "phase" to "get_config"
                )
            )
            PreshowRemoteConfig()
        }
    }

    fun pickIntro(
        config: PreshowRemoteConfig,
        lastUsedIntroId: String?,
        random: Random = Random.Default
    ): PreshowIntroDef? = Companion.pickIntro(config, lastUsedIntroId, random)

    private suspend fun fetchConfig(url: String): PreshowRemoteConfig? = withContext(Dispatchers.IO) {
        try {
            val client = okHttpClient.newBuilder()
                .connectTimeout(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string().orEmpty()
                if (body.isBlank()) return@use null
                parseConfig(body)?.takeIf { it.enabled || it.intros.isNotEmpty() || it.version > 0 }
            }
        } catch (e: Exception) {
            AppLogger.recordException(
                throwable = e,
                context = mapOf(
                    "error_area" to "PreshowConfigRepository",
                    "phase" to "fetch",
                    "url_host" to runCatching { Request.Builder().url(url).build().url.host }.getOrDefault("")
                )
            )
            null
        }
    }

    private suspend fun persistCache(config: PreshowRemoteConfig, nowMs: Long) {
        try {
            context.settingsDataStore.edit { prefs ->
                prefs[CONFIG_CACHE_KEY] = serializeConfig(config)
                prefs[CONFIG_FETCHED_AT_KEY] = nowMs
            }
        } catch (_: Exception) {
        }
    }

    private fun serializeConfig(config: PreshowRemoteConfig): String {
        val root = JSONObject()
            .put("version", config.version)
            .put("enabled", config.enabled)
            .put("defaultTrailerCount", config.defaultTrailerCount)
        val intros = JSONArray()
        for (intro in config.intros) {
            intros.put(
                JSONObject()
                    .put("id", intro.id)
                    .put("title", intro.title)
                    .put("url", intro.url)
                    .put("weight", intro.weight)
            )
        }
        root.put("intros", intros)
        return root.toString()
    }

    companion object {
        const val CONFIG_CACHE_KEY_NAME = "preshow_config_cache"
        const val CONFIG_FETCHED_AT_KEY_NAME = "preshow_config_fetched_at"
        const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
        const val FETCH_TIMEOUT_SECONDS = 5L

        val CONFIG_CACHE_KEY = stringPreferencesKey(CONFIG_CACHE_KEY_NAME)
        val CONFIG_FETCHED_AT_KEY = longPreferencesKey(CONFIG_FETCHED_AT_KEY_NAME)

        fun pickIntro(
            config: PreshowRemoteConfig,
            lastUsedIntroId: String?,
            random: Random = Random.Default
        ): PreshowIntroDef? {
            val candidates = config.intros.filter { it.url.isNotBlank() }
            if (candidates.isEmpty()) return null
            val pool = if (candidates.size > 1 && lastUsedIntroId != null) {
                candidates.filter { it.id != lastUsedIntroId }.ifEmpty { candidates }
            } else {
                candidates
            }
            val totalWeight = pool.sumOf { it.weight.coerceAtLeast(0.01) }
            var roll = random.nextDouble() * totalWeight
            for (candidate in pool) {
                roll -= candidate.weight.coerceAtLeast(0.01)
                if (roll <= 0.0) return candidate
            }
            return pool.last()
        }

        fun parseConfig(body: String): PreshowRemoteConfig? {
            return try {
                val root = JSONObject(body)
                val intros = mutableListOf<PreshowIntroDef>()
                val arr = root.optJSONArray("intros") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "").trim()
                    if (url.isBlank()) continue
                    intros.add(
                        PreshowIntroDef(
                            id = obj.optString("id", "").trim().ifBlank { "intro-$i" },
                            title = obj.optString("title", "").trim(),
                            url = url,
                            weight = if (obj.isNull("weight")) 1.0 else obj.optDouble("weight", 1.0).coerceIn(0.01, 100.0)
                        )
                    )
                }
                PreshowRemoteConfig(
                    version = root.optInt("version", 1),
                    enabled = root.optBoolean("enabled", true),
                    defaultTrailerCount = root.optInt("defaultTrailerCount", 2).coerceIn(0, 3),
                    intros = intros
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
