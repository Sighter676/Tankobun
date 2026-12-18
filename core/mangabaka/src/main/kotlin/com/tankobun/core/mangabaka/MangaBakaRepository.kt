package com.tankobun.core.mangabaka

import com.tankobun.core.model.*
import com.tankobun.core.network.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** Small on-demand cache; deliberately does not mirror either provider's database. */
class MangaBakaRepository(
    private val client: OkHttpClient,
    private val identity: CatalogIdentity = CatalogIdentity.Default,
    private val baseUrl: String = "https://api.mangabaka.org",
    /** While false, no request reaches MangaBaka; callers already treat failures as "catalog unavailable". */
    private val enabled: () -> Boolean = { true },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val searchLimiter = RespectfulRateLimiter(minSpacingMillis = 2_200L)
    private val limiter = RespectfulRateLimiter(minSpacingMillis = 400L)
    private val mutex = Mutex()
    private data class CachedResponse(val fetchedAt: Long, val body: JsonObject, val bytes: Int)
    private val cache = LinkedHashMap<String, CachedResponse>()
    private var cacheBytes = 0
    private var cacheGeneration = 0L
    private val locks = Array(32) { Mutex() }

    suspend fun clearCache() = mutex.withLock {
        cache.clear()
        cacheBytes = 0
        cacheGeneration++
    }

    internal suspend fun request(path: String, params: List<Pair<String, String>> = emptyList(), token: String? = null,
        method: String = "GET", body: JsonElement? = null, forceRefresh: Boolean = false,
        allowWhenDisabled: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        if (!enabled() && !allowWhenDisabled) throw MangaBakaDisabledException()
        val url = baseUrl.toHttpUrl().newBuilder().addPathSegments(path.trimStart('/')).apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val key = url.toString()
        // Private responses never enter the catalog cache or shared HTTP cache.
        val cacheable = token == null && method == "GET"
        suspend fun cached() = mutex.withLock { cache[key]?.takeIf { System.currentTimeMillis() - it.fetchedAt < 15 * 60_000L }?.body }
        if (cacheable && !forceRefresh) cached()?.let { return@withContext it }
        val requestGeneration = mutex.withLock { cacheGeneration }
        val lock = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]
        lock.withLock {
            if (cacheable && !forceRefresh) cached()?.let { return@withLock it }
            val rate = if (path.endsWith("/search")) searchLimiter else limiter
            rate.awaitTurn()
            val request = Request.Builder().url(url).header("User-Agent", "Tankobun (https://github.com/Tankobun/Tankobun)")
                .header("Accept", "application/json").apply {
                    if (token != null) { header("Authorization", "Bearer $token"); cacheControl(CacheControl.Builder().noCache().noStore().build()) }
                    else if (forceRefresh) cacheControl(CacheControl.FORCE_NETWORK)
                    if (method != "GET") method(method, body?.toString()?.toRequestBody("application/json".toMediaType()))
                }.build()
            var responseBytes = 0
            val response = client.newCall(request).awaitResponse().use { response ->
                rate.recordResponse(response.headers, response.code)
                if (!response.isSuccessful) throw IOException("MangaBaka HTTP ${response.code}")
                if (response.code == 204) return@use JsonObject(emptyMap())
                val bytes = requireNotNull(response.body).byteStream().use { it.readBytesLimited(8 * 1024 * 1024) }
                responseBytes = bytes.size
                json.parseToJsonElement(bytes.decodeToString()).jsonObject
            }
            if (cacheable) mutex.withLock {
                // A request started before manual cleanup must not refill the cleared cache.
                if (requestGeneration != cacheGeneration) return@withLock
                cache.remove(key)?.let { cacheBytes -= it.bytes }
                // Raw provider responses can be much larger than search pages. Bound the
                // aggregate payload as well as the count instead of retaining 80 large trees.
                if (responseBytes <= 4 * 1024 * 1024) {
                    cache[key] = CachedResponse(System.currentTimeMillis(), response, responseBytes)
                    cacheBytes += responseBytes
                }
                while (cache.size > 80 || cacheBytes > 4 * 1024 * 1024) {
                    cache.remove(cache.keys.first())?.let { cacheBytes -= it.bytes }
                }
            }
            response
        }
    }

    suspend fun tags(forceRefresh: Boolean = false, allowWhenDisabled: Boolean = false): List<CatalogTag> = withContext(Dispatchers.Default) {
        val rows = request("v1/tags", forceRefresh = forceRefresh, allowWhenDisabled = allowWhenDisabled).array("data").mapNotNull { it as? JsonObject }
            .filter { it.number("merged_with") == null }
        val byId = rows.mapNotNull { row -> row.number("id")?.toInt()?.let { it to row } }.toMap()
        rows.mapNotNull { row ->
            val id = row.number("id")?.toInt()?.takeIf { it > 0 } ?: return@mapNotNull null
            val name = row.text("name") ?: return@mapNotNull null
            val seen = mutableSetOf<Int>()
            var current: Int? = id
            var adult = false
            while (current != null && seen.add(current)) {
                val ancestor = byId[current] ?: break
                adult = adult || ancestor.text("content_rating") !in setOf("safe", "suggestive")
                current = ancestor.number("parent_id")?.toInt()
            }
            CatalogTag(
                key = "mb:$id", name = name,
                category = row.text("name_path")?.substringBeforeLast(" > ", "")?.takeIf { it.isNotBlank() },
                isAdult = adult, isGenre = row["is_genre"] == JsonPrimitive(true),
                mangaBakaId = id, parentId = row.number("parent_id")?.toInt(),
            )
        }
    }

    suspend fun search(query: String = "", page: Int = 1, limit: Int = 30, includeAdult: Boolean = false,
        sort: String = "relevance_desc", staff: String? = null, genres: Set<String> = emptySet(), tags: Set<String> = emptySet(),
        format: String? = null, status: String? = null, country: String? = null, year: Int? = null,
        tagIds: Set<Int> = emptySet(), oneShotTagId: Int? = null,
        selection: CatalogSearchFilters = CatalogSearchFilters(setOfNotNull(format), setOfNotNull(status), setOfNotNull(country), year?.let { PublicationYears(it, it) }),
        excludedTagIds: Set<Int> = emptySet(),
        allowWhenDisabled: Boolean = false,
    ): AnilistMediaPage {
        val branches = selection.mangaBakaBranches()
        if (branches.isEmpty()) return AnilistMediaPage(emptyList(), page, false)
        val perBranch = ((limit.coerceIn(1, 100) + branches.size - 1) / branches.size).coerceAtLeast(1)
        val common = mutableListOf("page" to page.toString(), "limit" to perBranch.toString(), "schema" to "full", "sort_by" to sort)
        if (query.isNotBlank()) common += "q" to query
        if (!staff.isNullOrBlank()) common += "staff" to staff
        if (!includeAdult) { common += "content_rating" to "safe"; common += "content_rating" to "suggestive" }
        val statuses = mapOf("FINISHED" to "completed", "RELEASING" to "releasing", "HIATUS" to "hiatus", "CANCELLED" to "cancelled", "NOT_YET_RELEASED" to "upcoming")
        if (selection.statuses.any { it !in statuses }) return AnilistMediaPage(emptyList(), page, false)
        selection.statuses.sorted().forEach { common += "status" to statuses.getValue(it) }
        selection.years?.from?.let { common += "published_start_date_lower" to "$it-01-01" }
        selection.years?.to?.let { common += "published_start_date_upper" to "$it-12-31" }
        // MangaBaka supports chapter bounds natively; apply them server-side so the
        // requested page contains long-running series instead of relying on local guesses.
        selection.chapters?.from?.let { common += "chapters_lower" to it.toString() }
        selection.chapters?.to?.let { common += "chapters_upper" to it.toString() }
        val names = genres + tags
        val needsOneShot = branches.any { it.oneShot != null }
        val available = if (names.isNotEmpty() || (needsOneShot && oneShotTagId == null)) this.tags(allowWhenDisabled = allowWhenDisabled) else emptyList()
        val resolvedIds = tagIds.toMutableSet()
        for (name in names) {
            val matches = available.filter { it.name.catalogNameKey() == name.catalogNameKey() }
            val tag = matches.singleOrNull() ?: matches.takeIf { it.map(CatalogTag::category).distinct().size == 1 }?.firstOrNull()
                ?: return AnilistMediaPage(emptyList(), page, false)
            resolvedIds += tag.mangaBakaId ?: return AnilistMediaPage(emptyList(), page, false)
        }
        resolvedIds.filter { it > 0 }.sorted().forEach { common += "tag" to it.toString() }
        excludedTagIds.filter { it > 0 }.sorted().forEach { common += "tag_not" to it.toString() }
        if (resolvedIds.isNotEmpty() || needsOneShot) common += "tag_mode" to "and"
        val oneShotId = oneShotTagId ?: available.singleOrNull { it.name == "One Shot" }?.mangaBakaId
        if (needsOneShot && oneShotId == null) return AnilistMediaPage(emptyList(), page, false)
        val results = branches.map { branch ->
            val params = common.toMutableList()
            branch.types.sorted().forEach { params += "type" to it }
            if (branch.excludeNovels) params += "type_not" to "novel"
            branch.oneShot?.let { params += (if (it) "tag" else "tag_not") to oneShotId.toString() }
            mapPage(request("v2/series/search", params, allowWhenDisabled = allowWhenDisabled), page, includeAdult)
        }
        val media = results.flatMap { it.media }.distinctBy { it.id }
        val enrichedMedia = if (selection.chapters != null) {
            // The server-side chapter bounds already select matching series. Keep the
            // browse request bounded: enrich missing totals in one batch, not serial
            // per-series detail calls that can outlive the catalog search timeout.
            enrichMissingChapterCounts(media, includeAdult, allowWhenDisabled, fetchPerSeriesDetails = false)
        } else {
            media
        }
        return AnilistMediaPage(enrichedMedia, page, results.any { it.hasNextPage })
    }

    /**
     * Search records already contain MangaBaka's aggregated total_chapters when known.
     * For missing totals, batch-fetch full records first, then use a small number of
     * per-series source-detail lookups for records still missing a count.
     */
    private suspend fun enrichMissingChapterCounts(
        media: List<AnilistMedia>,
        includeAdult: Boolean,
        allowWhenDisabled: Boolean,
        fetchPerSeriesDetails: Boolean = true,
    ): List<AnilistMedia> {
        val candidates = media.filter { it.chapters == null && it.mangaBakaId != null }
        if (candidates.isEmpty()) return media

        val ids = candidates.mapNotNull { it.mangaBakaId }.distinct()
        val batchRecords = try {
            request(
                "v2/series/batch",
                ids.map { "id" to it.toString() } + ("schema" to "full"),
                allowWhenDisabled = allowWhenDisabled,
            ).array("data").mapNotNull { it as? JsonObject }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            emptyList()
        }

        val batchDetails = batchRecords.mapNotNull { row ->
            val base = MangaBakaMapper.media(row) ?: return@mapNotNull null
            val enriched = base.withMangaBakaSourceMetadata(row)
            enriched.mangaBakaId?.let { it to enriched }
        }.toMap()

        var enrichedMedia = media.map { original ->
            val details = batchDetails[original.mangaBakaId]
            if (details == null) original else original.withFallbackDetails(details.copy(id = original.id))
        }

        if (fetchPerSeriesDetails) {
            // Full source snapshots can contain chapter counts absent from the aggregate.
            // This fallback is reserved for explicit details requests, never whole browse pages.
            val unresolved = enrichedMedia
                .filter { it.chapters == null && it.mangaBakaId != null }
                .take(6)
            for (original in unresolved) {
                val detail = try {
                    details(requireNotNull(original.mangaBakaId), includeAdult, allowWhenDisabled = allowWhenDisabled)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    null
                }
                if (detail?.chapters != null && detail.mangaBakaId == original.mangaBakaId) {
                    enrichedMedia = enrichedMedia.map { item ->
                        if (item.id == original.id) item.withFallbackDetails(detail.copy(id = item.id)) else item
                    }
                }
            }
        }
        return enrichedMedia
    }

    private suspend fun mapPage(result: JsonObject, page: Int, includeAdult: Boolean): AnilistMediaPage {
        val media = result.array("data").mapNotNull { MangaBakaMapper.media(it.jsonObject) }
            .filter { includeAdult || !it.isAdult }.map { identity.resolve(it) }
        return AnilistMediaPage(media.distinctBy { it.id }, page, result.obj("pagination")["next"].let { it != null && it !is JsonNull })
    }

    suspend fun findByAniList(id: Int, allowWhenDisabled: Boolean = false): AnilistMedia? {
        val candidates = request(
            "v1/source/anilist/$id",
            listOf("with_source_response" to "false", "with_series" to "true"),
            allowWhenDisabled = allowWhenDisabled,
        )
            .obj("data").array("series").mapNotNull { MangaBakaMapper.media(it.jsonObject) }
            .filter { it.anilistId == id }
        // A provider ID may point to several MangaBaka records (for example, related
        // editions or a novel alongside the manga). Prefer the main manga instead of
        // returning null just because the mapping is not unique.
        val match = candidates.firstOrNull { it.format == "MANGA" }
            ?: candidates.firstOrNull { it.format != "NOVEL" }
            ?: candidates.firstOrNull()
        return match?.let { identity.resolve(it) }
    }

    suspend fun details(id: Int, includeAdult: Boolean = false, allowWhenDisabled: Boolean = false): AnilistMedia? {
        val data = request("v2/series/$id", listOf("schema" to "full"), allowWhenDisabled = allowWhenDisabled).obj("data")
        val media = MangaBakaMapper.media(data) ?: return null
        if (media.isAdult && !includeAdult) return null
        val banner = try { MangaBakaMapper.banner(request("v1/series/$id/images", listOf("type" to "banner", "limit" to "50"), allowWhenDisabled = allowWhenDisabled), includeAdult) }
            catch (error: Exception) { if (error is CancellationException) throw error; null }
        val base = media.copy(bannerImage = banner)
        val enriched = if (base.staff.isEmpty() || base.startDateYear == null || base.chapters == null || base.volumes == null || base.bannerImage == null) {
            try { base.withMangaBakaSourceMetadata(request("v1/series/$id/full", allowWhenDisabled = allowWhenDisabled).obj("data")) }
            catch (error: Exception) { if (error is CancellationException) throw error; base }
        } else base
        return identity.resolve(enriched)
    }

    /** Only Home's five visible works need the larger cover and upstream presentation data. */
    suspend fun artwork(media: com.tankobun.core.model.AnilistMedia, includeAdult: Boolean): com.tankobun.core.model.AnilistMedia? {
        val id = media.mangaBakaId ?: return null
        if (media.isAdult && !includeAdult) return null
        val full = request("v1/series/$id/full").obj("data")
        if (full.number("id")?.toInt() != id || (!includeAdult && full.text("content_rating") !in setOf("safe", "suggestive"))) return null
        val enriched = media.copy(coverImage = MangaBakaMapper.cover(full, highResolution = true) ?: media.coverImage)
            .withMangaBakaSourceMetadata(full)
        return if (enriched.bannerImage != null) enriched else enriched.copy(
            bannerImage = MangaBakaMapper.banner(request("v1/series/$id/images", listOf("type" to "banner", "limit" to "50")), includeAdult),
        )
    }

    suspend fun recommendations(id: Int, page: Int, includeAdult: Boolean): AnilistRecommendationPage {
        // The similarity endpoint is a bounded list, not a paginated search endpoint.
        if (page != 1) return AnilistRecommendationPage(emptyList(), page, false)
        val result = request("v2/series/$id/similar", recommendationParams(includeAdult) + ("limit" to "24"))
        return AnilistRecommendationPage(rankedSeries(result, includeAdult).map { AnilistRecommendation(it, null) }, 1, false)
    }

    suspend fun mix(seeds: List<Int>, includeAdult: Boolean, limit: Int = 36, forceRefresh: Boolean = false): List<AnilistMedia> {
        val ids = seeds.filter { it > 0 }.distinct().take(5)
        if (ids.isEmpty()) return emptyList()
        val params = recommendationParams(includeAdult) + ids.map { "series" to it.toString() } +
            listOf("strict" to "true", "limit" to limit.coerceIn(1, 50).toString())
        return rankedSeries(request("v2/series/mix", params, forceRefresh = forceRefresh), includeAdult).filter { it.mangaBakaId !in ids }
    }

    private fun recommendationParams(includeAdult: Boolean) = buildList {
        add("schema" to "full")
        if (!includeAdult) { add("content_rating" to "safe"); add("content_rating" to "suggestive") }
    }

    private suspend fun rankedSeries(result: JsonObject, includeAdult: Boolean): List<AnilistMedia> = result.array("data")
        .mapNotNull { (it as? JsonObject)?.obj("series")?.let(MangaBakaMapper::media) }
        .filter { includeAdult || !it.isAdult }.map { identity.resolve(it) }.distinctBy { it.id }

    suspend fun profile(token: String): MangaBakaProfile {
        val data = request("v1/my/profile", token = token).obj("data")
        require(data.strings("scopes").containsAll(listOf("library.read", "library.write"))) { "Token needs library.read and library.write" }
        return MangaBakaProfile(requireNotNull(data.text("id")), data.text("nickname") ?: data.text("preferred_username") ?: "MangaBaka")
    }

    suspend fun library(token: String, page: Int): MangaBakaLibraryPage {
        val response = request("v2/my/library", listOf("page" to page.toString(), "limit" to "100", "schema" to "full"), token)
        val entries = response.array("data").mapNotNull { raw ->
            val row = raw.jsonObject
            val media = MangaBakaMapper.media(row.obj("series"))?.let { identity.resolve(it) } ?: return@mapNotNull null
            val entry = row.obj("entry")
            media to AnilistListEntry(
                id = -kotlin.math.abs(media.id), mediaId = media.id,
                status = when (entry.text("state")) { "reading" -> MediaStatus.CURRENT; "completed" -> MediaStatus.COMPLETED; "dropped" -> MediaStatus.DROPPED; "paused" -> MediaStatus.PAUSED; "rereading" -> MediaStatus.REPEATING; else -> MediaStatus.PLANNING },
                progress = entry.number("progress_chapter")?.toInt()?.coerceAtLeast(0) ?: 0,
                score = entry.number("rating"), notes = entry.text("note"), private = entry["is_private"] == JsonPrimitive(true),
                customLists = emptyList(), updatedAtEpochSeconds = null,
            )
        }
        return MangaBakaLibraryPage(entries, response.obj("pagination")["next"].let { it != null && it !is JsonNull })
    }

    suspend fun updateTracking(token: String, id: Int, payload: String) {
        // Batch with one entry is the documented atomic create-or-patch operation.
        val fields = json.parseToJsonElement(payload).jsonObject
        val body = JsonArray(listOf(JsonObject(fields + ("series_id" to JsonPrimitive(id)))))
        request("v1/my/library/batch", token = token, method = "POST", body = body)
    }
    suspend fun deleteTracking(token: String, id: Int) {
        try { request("v1/my/library/$id", token = token, method = "DELETE") }
        catch (e: IOException) { if (e.message != "MangaBaka HTTP 404") throw e }
    }
}

/** MangaBaka is a beta feature; this is thrown instead of making a request while it is off. */
class MangaBakaDisabledException : IOException("MangaBaka is turned off")

data class MangaBakaProfile(val id: String, val name: String)
data class MangaBakaLibraryPage(val entries: List<Pair<AnilistMedia, AnilistListEntry>>, val hasNextPage: Boolean)
