package com.sagemoon1996.asiashow

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class AsiaShowProvider : MainAPI() {

    override var mainUrl = "https://asiashow.net"
    override var name = "AsiaShow"
    override var lang = "ar"

    override val hasMainPage = true

    override val supportedTypes = setOf(
        TvType.TvSeries,
        TvType.Movie
    )

    // data format: "vx:<key>|<section html url>" = ajax list with html fallback, otherwise a plain html url
    override val mainPage = mainPageOf(
        "$mainUrl/%D8%A3%D8%AE%D8%B1-%D8%A7%D9%84%D8%AD%D9%84%D9%82%D8%A7%D8%AA/" to "آخر الحلقات",
        "vx:series|$mainUrl/series/" to "المسلسلات",
        "vx:movies|$mainUrl/movies/" to "الأفلام",
        "vx:shows|$mainUrl/genre/shows/" to "البرامج",
        "$mainUrl/country/kr/" to "الكورية",
        "$mainUrl/country/cn/" to "الصينية",
        "$mainUrl/country/jp/" to "اليابانية",
        "$mainUrl/country/th/" to "التايلاندية"
    )

    private val searchPostTypes =
        """{"movies":{"filter_key":"keywords","taxonomies":[]},"series":{"filter_key":"keywords","taxonomies":[]}}"""

    private val episodeTitleSuffix = Regex(
        """\s*[-–:]?\s*(?:الموسم\s*\d+\s*)?(?:الحلقة|حلقة)\s*\d+.*$""",
        RegexOption.IGNORE_CASE
    )
    private val seasonRegex = Regex("""(?:الموسم|موسم|season)[-\s]*(\d+)""", RegexOption.IGNORE_CASE)
    private val episodeRegex = Regex("""(?:الحلقة|حلقة|episode|ep)[-\s]*(\d+)""", RegexOption.IGNORE_CASE)
    private val backgroundRegex = Regex("""url\(\s*['"]?([^'")\s]+)['"]?\s*\)""")

    private val ajaxHeaders = mapOf("X-Requested-With" to "XMLHttpRequest", "Accept" to "*/*")

    private val posterCache = ConcurrentHashMap<String, String>()
    @Volatile
    private var cfKiller = CloudflareKiller()

    // ───────────────────────── network ─────────────────────────

    /** صفحة تحدّي Cloudflare: "Just a moment" أو "Performing security verification" */
    private fun looksBlocked(response: NiceResponse): Boolean {
        if (response.code == 403 || response.code == 503) return true
        val text = response.text
        return text.contains("Just a moment", ignoreCase = true) ||
            text.contains("Performing security verification", ignoreCase = true) ||
            text.contains("Attention Required", ignoreCase = true)
    }

    // حالة Cloudflare: نحلّو بالـ WebView مرة وحدة (تحت قفل)، والباقي يستعمل الكوكي المحفوظة
    @Volatile
    private var cfSolved = false

    @Volatile
    private var cfCooldownUntil = 0L

    private val cfMutex = Mutex()

    // اختياري (احتياط للتلفزة إذا الـ WebView ما خدمش): كوكي cf_clearance والـ User-Agent من نفس المتصفح ونفس الشبكة
    private val manualCookie = ""
    private val manualUserAgent = ""

    private val gate = Semaphore(3)

    // كاش للصفحة الرئيسية: 10 دقائق، ونرجّعو حتى لو منتهي إذا الطلب الجديد فشل
    private val pageCache = ConcurrentHashMap<String, Pair<Long, HomePageResponse>>()

    private fun withManual(headers: Map<String, String>): Map<String, String> {
        if (manualCookie.isBlank() && manualUserAgent.isBlank()) return headers
        return headers.toMutableMap().apply {
            if (manualCookie.isNotBlank()) put("Cookie", "cf_clearance=$manualCookie")
            if (manualUserAgent.isNotBlank()) put("User-Agent", manualUserAgent)
        }
    }

    /**
     * 1) إذا Cloudflare اتحلّ: نستعمل الـ interceptor (يزيد الكوكي المحفوظة).
     * 2) طلب عادي؛ إذا رجع تحدّي، نحلّو بالـ WebView مرة وحدة بمهلة 60 ثانية والباقي ينتظر.
     * 3) إذا فشل الحل، ما نعاودوش لمدة دقيقتين باش ما نعلّقوش التطبيق.
     */
    private suspend fun fetch(
        url: String,
        referer: String? = mainUrl,
        headers: Map<String, String> = emptyMap()
    ): NiceResponse {
        // سيرفرات الفيديو (71stream وغيرها): طلب عادي، بدون Cloudflare ولا قفل
        if (!hostOf(url).endsWith("asiashow.net")) {
            return withTimeoutOrNull(20_000L) {
                app.get(url, referer = referer, headers = headers)
            } ?: throw java.io.IOException("timeout: $url")
        }

        val h = withManual(headers)

        if (cfSolved) {
            val viaKiller = gate.withPermit {
                withTimeoutOrNull(25_000L) {
                    app.get(url, referer = referer, headers = h, interceptor = cfKiller)
                }
            }
            if (viaKiller != null && !looksBlocked(viaKiller)) return viaKiller
            // الكوكي المحفوظة انتهت: CloudflareKiller ما يجدّدهاش وحدو، فنبدّلو بنسخة جديدة باش يعاود الحل
            cfSolved = false
            cfKiller = CloudflareKiller()
            cfCooldownUntil = 0L
        }

        // 3 طلبات فقط في نفس الوقت للموقع
        val plain = gate.withPermit {
            withTimeoutOrNull(20_000L) {
                app.get(url, referer = referer, headers = h)
            }
        } ?: throw java.io.IOException("timeout: $url")

        if (!looksBlocked(plain)) return plain

        if (System.currentTimeMillis() < cfCooldownUntil) {
            throw java.io.IOException("cloudflare blocked (cooldown)")
        }

        var firstResult: NiceResponse? = null
        cfMutex.withLock {
            if (!cfSolved) {
                cfKiller = CloudflareKiller()
                val solved = withTimeoutOrNull(60_000L) {
                    app.get(url, referer = referer, headers = h, interceptor = cfKiller)
                }
                if (solved != null && !looksBlocked(solved)) {
                    cfSolved = true
                    firstResult = solved
                } else {
                    cfCooldownUntil = System.currentTimeMillis() + 45_000L
                }
            }
        }

        firstResult?.let { return it }
        if (!cfSolved) throw java.io.IOException("cloudflare blocked")

        val retry = gate.withPermit {
            withTimeoutOrNull(25_000L) {
                app.get(url, referer = referer, headers = h, interceptor = cfKiller)
            }
        } ?: throw java.io.IOException("timeout: $url")

        if (looksBlocked(retry)) throw java.io.IOException("cloudflare blocked")
        return retry
    }

    /** محاولتان، ونرجّع null إذا فشلتا */
    private suspend fun fetchRetry(
        url: String,
        referer: String? = mainUrl,
        headers: Map<String, String> = emptyMap(),
        attempts: Int = 2
    ): NiceResponse? {
        repeat(attempts) {
            try {
                val response = fetch(url, referer, headers)
                if (response.code in 200..299) return response
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** للصفحات اللي لازمين لها نتيجة (تفاصيل/روابط): إذا فشلت نرمي خطأ فيه السبب باش يظهر في التطبيق */
    private suspend fun fetchPage(url: String): NiceResponse {
        var reason = "unknown"
        for (attempt in 1..2) {
            try {
                val response = fetch(url)
                if (response.code in 200..299) return response
                reason = "HTTP ${response.code}"
                if (response.code == 404) break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reason = e.message ?: e.javaClass.simpleName
            }
        }
        throw ErrorLoadingException("AsiaShow: $reason\n$url")
    }

    // ───────────────────────── helpers ─────────────────────────

    private fun hrefOf(element: Element): String {
        val abs = element.attr("abs:href").trim()
        if (abs.startsWith("http")) return abs

        val href = element.attr("href").trim()
        return when {
            href.startsWith("http") -> href
            href.startsWith("//") -> "https:$href"
            href.startsWith("/") -> "$mainUrl$href"
            href.isNotBlank() -> "$mainUrl/${href.trimStart('/')}"
            else -> ""
        }
    }

    private fun normalizeImage(src: String): String? {
        return when {
            src.startsWith("http") -> src
            src.startsWith("//") -> "https:$src"
            src.startsWith("/") -> "$mainUrl$src"
            else -> null
        }
    }

    private fun imageOf(element: Element?): String? {
        if (element == null) return null

        val img = element.selectFirst("img.etk-card-img") ?: element.selectFirst("img")
        if (img != null) {
            val src = img.attr("data-src")
                .ifBlank { img.attr("data-lazy-src") }
                .ifBlank { img.attr("src") }
                .ifBlank { img.attr("srcset").trim().substringBefore(" ") }
                .trim()
            normalizeImage(src)?.let { return it }
        }

        val style = element.selectFirst("[style*=background-image]")?.attr("style").orEmpty()
        return backgroundRegex.find(style)?.groupValues?.get(1)?.let { normalizeImage(it) }
    }

    private fun normalizeUrl(url: String): String {
        if (url.isBlank()) return ""
        val clean = url.substringBefore('?').substringBefore('#')
        val path = clean.substringAfter("://").substringAfter('/', "")
        val decoded = try {
            URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            return clean
        }
        val encoded = decoded.split("/").joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        return "$mainUrl/$encoded"
    }

    private fun slugOf(url: String, section: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val raw = path.substringAfter("/$section/", "").trim('/')
        return try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    private fun seriesSlugFromEpisodeSlug(episodeSlug: String): String {
        return episodeSlug
            .replace(Regex("""-(?:الحلقة|حلقة|episode|ep)-?\d+.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""-(?:الموسم|موسم|season)-?\d+.*$""", RegexOption.IGNORE_CASE), "")
    }

    private fun seriesUrlFromEpisodeUrl(episodeUrl: String): String? {
        val episodeSlug = slugOf(episodeUrl, "episodes")
        if (episodeSlug.isBlank()) return null
        val seriesSlug = seriesSlugFromEpisodeSlug(episodeSlug)
        if (seriesSlug.isBlank() || seriesSlug == episodeSlug) return null
        return "$mainUrl/series/" + URLEncoder.encode(seriesSlug, "UTF-8").replace("+", "%20") + "/"
    }

    /** نجيب رابط المسلسل الحقيقي من صفحة الحلقة، وإذا فشل نستعمل الاستنتاج من الـslug */
    private suspend fun resolveSeriesUrl(episodeUrl: String): String? {
        val derived = seriesUrlFromEpisodeUrl(episodeUrl)
        val episodeSlug = slugOf(episodeUrl, "episodes")
        val document = fetchRetry(episodeUrl)?.document ?: return derived

        val candidates = document.select("a[href*='/series/']").mapNotNull { link ->
            val href = hrefOf(link)
            val slug = slugOf(href, "series")
            if (slug.isBlank()) null else normalizeUrl(href) to slug
        }

        return candidates
            .filter { episodeSlug.startsWith(it.second) }
            .maxByOrNull { it.second.length }
            ?.first
            ?: derived
            ?: candidates.firstOrNull()?.first
    }

    private fun hostOf(url: String): String {
        return try {
            URI(url).host?.lowercase() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun originOf(url: String): String {
        return try {
            val u = URI(url)
            "${u.scheme}://${u.host}/"
        } catch (_: Exception) {
            "$mainUrl/"
        }
    }

    private fun collectStrings(node: Any?, out: MutableList<String>) {
        when (node) {
            is String -> out.add(node)
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) collectStrings(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) collectStrings(node.opt(i), out)
        }
    }

    private fun extractHtml(text: String): String {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{")) return text
        return try {
            val parts = mutableListOf<String>()
            collectStrings(JSONObject(trimmed), parts)
            parts.filter { it.contains("<") }.joinToString("\n").ifBlank { text }
        } catch (_: Exception) {
            text
        }
    }

    // ───────────────────────── lists ─────────────────────────

    private fun buildCard(link: Element, card: Element): SearchResponse? {
        val rawUrl = hrefOf(link)
        if (rawUrl.isBlank() || !hostOf(rawUrl).endsWith("asiashow.net")) return null

        val rawTitle = card.selectFirst(".etk-card-title")?.text()?.trim()
            .orEmpty()
            .ifBlank { link.attr("title").trim() }
            .ifBlank { link.text().trim() }

        val poster = imageOf(card)

        return when {
            rawUrl.contains("/series/", true) -> {
                if (rawTitle.isBlank()) return null
                newTvSeriesSearchResponse(rawTitle, normalizeUrl(rawUrl), TvType.TvSeries) {
                    this.posterUrl = poster
                }
            }

            rawUrl.contains("/movies/", true) -> {
                if (rawTitle.isBlank()) return null
                newMovieSearchResponse(rawTitle, normalizeUrl(rawUrl), TvType.Movie) {
                    this.posterUrl = poster
                }
            }

            rawUrl.contains("/episodes/", true) -> {
                val episodeSlug = slugOf(rawUrl, "episodes")
                val derivedSlug = seriesSlugFromEpisodeSlug(episodeSlug)

                // نخلّيو رابط الحلقة، وload() يجيب المسلسل الحقيقي من صفحتها (الـslug المستنتج ممكن يكون غالط)
                val targetUrl = normalizeUrl(rawUrl)

                val title = rawTitle.replace(episodeTitleSuffix, "").trim()
                    .ifBlank { derivedSlug.replace('-', ' ').trim() }
                    .ifBlank { rawTitle }
                    .ifBlank { episodeSlug.replace('-', ' ').trim() }
                if (title.isBlank()) return null

                newTvSeriesSearchResponse(title, targetUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            }

            else -> null
        }
    }

    private fun parseCards(text: String): List<SearchResponse> {
        val document = Jsoup.parse(extractHtml(text), mainUrl)

        val fromPreviews = document.select(".ts-preview").mapNotNull { card ->
            val link = card.selectFirst("a.etk-card-link[href]")
                ?: card.selectFirst("a[href*='/series/'], a[href*='/movies/'], a[href*='/episodes/']")
                ?: return@mapNotNull null
            buildCard(link, card)
        }
        if (fromPreviews.isNotEmpty()) return fromPreviews.distinctBy { it.url }

        return document.select("a.etk-card-link[href]")
            .mapNotNull { link -> buildCard(link, link.parent() ?: link) }
            .distinctBy { it.url }
    }

    private fun ajaxUrl(key: String, page: Int): String? {
        val base = "$mainUrl/?vx=1&action=search_posts"
        return when (key) {
            "movies" -> "$base&type=movies&countries=&genres=&year=&sort=&pg=$page&limit=40&__template_id=89530"
            "series" -> "$base&type=series&countries=&genres=&year=&sort=&pg=$page&limit=40&__template_id=89530"
            "shows" -> "$base&type=series&country=&genres=shows&year=&pg=$page&limit=40&__template_id=83304"
            else -> null
        }
    }

    private suspend fun fetchAjaxList(key: String, page: Int, sectionUrl: String): List<SearchResponse> {
        val base = ajaxUrl(key, page) ?: return emptyList()

        // المحاولة الثانية تزيد __offset و__exclude (موجودين في طلبات الموقع الأصلية)
        val variants = listOf(base, "$base&__offset=${(page - 1) * 40}&__exclude=")

        for (variant in variants) {
            val response = try {
                fetch(variant, sectionUrl, ajaxHeaders)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            if (response != null && response.code in 200..299) {
                val items = parseCards(response.text)
                if (items.isNotEmpty()) return items
            }
        }
        return emptyList()
    }

    private suspend fun fetchHtmlList(url: String): List<SearchResponse> {
        val response = fetchRetry(url, attempts = 2) ?: return emptyList()
        return parseCards(response.text)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val key = "${request.data}#$page"
        val now = System.currentTimeMillis()
        val cached = pageCache[key]
        if (cached != null && now - cached.first < 10 * 60_000L) return cached.second

        val fresh = withTimeoutOrNull(100_000L) { loadMainPage(page, request) }
        if (fresh != null && fresh.items.any { it.list.isNotEmpty() }) {
            pageCache[key] = now to fresh
            return fresh
        }

        return cached?.second ?: fresh ?: newHomePageResponse(request.name, emptyList(), false)
    }

    private suspend fun loadMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data

        if (data.startsWith("vx:")) {
            val spec = data.removePrefix("vx:")
            val key = spec.substringBefore("|")
            val sectionUrl = spec.substringAfter("|")

            var items = fetchAjaxList(key, page, sectionUrl)
            var hasNext = items.isNotEmpty()

            if (items.isEmpty() && page == 1) {
                items = fetchHtmlList(sectionUrl)
                hasNext = false
            }
            return newHomePageResponse(request.name, items, hasNext)
        }

        if (page > 1) return newHomePageResponse(request.name, emptyList(), false)
        return newHomePageResponse(request.name, fetchHtmlList(data), false)
    }

    // ───────────────────────── search ─────────────────────────

    private suspend fun fetchPoster(url: String): String? {
        posterCache[url]?.let { return it }
        return try {
            val document = withTimeoutOrNull(8_000L) { fetchRetry(url, attempts = 1)?.document }
            val poster = document?.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?.takeIf { it.startsWith("http") }
                ?: document?.selectFirst("img[src*='image.tmdb.org/t/p/w500']")?.attr("src")?.trim()
                    ?.takeIf { it.startsWith("http") }
            if (poster != null) posterCache[url] = poster
            poster
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 3) return emptyList()

        val url = "$mainUrl/?vx=1&action=quick_search" +
            "&search=${URLEncoder.encode(q, "UTF-8")}" +
            "&post_types=${URLEncoder.encode(searchPostTypes, "UTF-8")}"

        return try {
            val response = fetchRetry(url, mainUrl, ajaxHeaders) ?: return emptyList()
            val data = JSONObject(response.text).optJSONArray("data") ?: return emptyList()

            val results = buildList {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val title = Jsoup.parse(item.optString("title")).text().trim()
                    val link = item.optString("link").trim()
                    if (title.isBlank() || link.isBlank()) continue

                    val full = when {
                        link.startsWith("http") -> link
                        link.startsWith("/") -> "$mainUrl$link"
                        else -> "$mainUrl/$link"
                    }
                    val poster = item.optString("logo").trim().takeIf { it.startsWith("http") }

                    when {
                        full.contains("/series/", true) -> add(
                            newTvSeriesSearchResponse(title, normalizeUrl(full), TvType.TvSeries) {
                                this.posterUrl = poster
                            }
                        )

                        full.contains("/movies/", true) -> add(
                            newMovieSearchResponse(title, normalizeUrl(full), TvType.Movie) {
                                this.posterUrl = poster
                            }
                        )
                    }
                }
            }.distinctBy { it.url }

            // البحث ما يرجّعش بوسترات: نجيبها من صفحة كل نتيجة (أول 15) بالتوازي
            coroutineScope {
                results.take(15)
                    .filter { it.posterUrl.isNullOrBlank() }
                    .map { result -> async { result.posterUrl = fetchPoster(result.url) } }
                    .awaitAll()
            }

            results
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ───────────────────────── details ─────────────────────────

    private class EpisodeCandidate(
        val url: String,
        val slug: String,
        var card: Element,
        val index: Int
    )

    private val altTried = ConcurrentHashMap.newKeySet<String>()

    /** الرابط ما خدمش (غالبًا slug غالط في مسلسل جديد): نبحثو بالعنوان ونجيبو الرابط الصحيح */
    private suspend fun findAlternativeUrl(url: String): String? {
        val section = when {
            url.contains("/series/", true) -> "series"
            url.contains("/movies/", true) -> "movies"
            else -> return null
        }
        val slug = slugOf(url, section)
        val query = slug.replace('-', ' ').trim()
        if (query.length < 3) return null

        val searchUrl = "$mainUrl/?vx=1&action=quick_search" +
            "&search=${URLEncoder.encode(query, "UTF-8")}" +
            "&post_types=${URLEncoder.encode(searchPostTypes, "UTF-8")}"

        val response = fetchRetry(searchUrl, mainUrl, ajaxHeaders, attempts = 1) ?: return null
        val data = (try {
            JSONObject(response.text).optJSONArray("data")
        } catch (_: Exception) {
            null
        }) ?: return null

        var best: String? = null
        var bestScore = -1
        for (i in 0 until data.length()) {
            val link = data.optJSONObject(i)?.optString("link")?.trim().orEmpty()
            if (!link.contains("/$section/", true)) continue

            val full = if (link.startsWith("http")) link else "$mainUrl/${link.trimStart('/')}"
            val candidate = normalizeUrl(full)
            val score = slug.commonPrefixWith(slugOf(candidate, section)).length
            if (score > bestScore) {
                best = candidate
                bestScore = score
            }
        }

        return best?.takeIf { bestScore >= 3 && slugOf(it, section) != slug }
    }

    /** إذا فشل التحميل: نعرض السبب في صفحة العمل نفسها (ما نقدروش نقراو الـlogcat من التلفزة) */
    private suspend fun failureResponse(url: String, reason: String?): LoadResponse {
        val text = reason?.lineSequence()?.firstOrNull()?.trim().orEmpty().ifBlank { "unknown" }
        return newMovieLoadResponse("⚠ تعذّر التحميل: $text", url, TvType.Movie, url) {
            this.plot = "AsiaShow\n$text\n$url"
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        if (url.contains("/episodes/", true)) {
            val seriesUrl = resolveSeriesUrl(url)
                ?: return failureResponse(url, "series not found for episode")
            return load(seriesUrl)
        }

        val document = try {
            fetchPage(url).document
        } catch (e: ErrorLoadingException) {
            if (altTried.add(url)) {
                try {
                    val alternative = findAlternativeUrl(url)
                    if (alternative != null) return load(alternative)
                } finally {
                    altTried.remove(url)
                }
            }
            return failureResponse(url, e.message)
        }

        val title = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.replace(Regex("""\s*[–—-]\s*(?:اسيا|آسيا)\s*شو.*$"""), "")
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: return failureResponse(url, "no title in page")

        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: document.selectFirst("img[src*='image.tmdb.org/t/p/w500']")?.attr("src")?.trim()

        val plot = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }

        if (url.contains("/movies/", true)) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        val seriesSlug = slugOf(url, "series")
        val byUrl = LinkedHashMap<String, EpisodeCandidate>()

        document.select("a[href*='/episodes/']").forEachIndexed { index, link ->
            val epUrl = normalizeUrl(hrefOf(link))
            if (epUrl.isBlank()) return@forEachIndexed
            val card = link.closest(".ts-preview") ?: link

            val existing = byUrl[epUrl]
            if (existing == null) {
                byUrl[epUrl] = EpisodeCandidate(epUrl, slugOf(epUrl, "episodes"), card, index)
            } else if (imageOf(existing.card) == null && imageOf(card) != null) {
                // نفس الحلقة ظهرت مرتين (مثلًا زر في أعلى الصفحة): نخلّي البطاقة اللي فيها صورة
                existing.card = card
            }
        }
        val candidates = byUrl.values.toList()

        val related = candidates.filter { seriesSlug.isNotBlank() && it.slug.startsWith(seriesSlug) }
        val chosen = related.ifEmpty { candidates }

        val episodes = chosen.map { c ->
            val cardTitle = c.card.selectFirst(".etk-card-title")?.text()?.trim().orEmpty()
            val seasonNumber = seasonRegex.find(c.slug)?.groupValues?.get(1)?.toIntOrNull()
                ?: seasonRegex.find(cardTitle)?.groupValues?.get(1)?.toIntOrNull()
                ?: 1
            val episodeNumber = episodeRegex.find(c.slug)?.groupValues?.get(1)?.toIntOrNull()
                ?: episodeRegex.find(cardTitle)?.groupValues?.get(1)?.toIntOrNull()
                ?: (c.index + 1)

            newEpisode(c.url) {
                this.name = cardTitle.ifBlank { "الحلقة $episodeNumber" }
                this.season = seasonNumber
                this.episode = episodeNumber
                this.posterUrl = imageOf(c.card) ?: poster
            }
        }.sortedWith(
            compareBy<Episode>({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
        )

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    // ───────────────────────── links ─────────────────────────

    private fun decodeServerUrl(encoded: String): String? {
        val value = encoded.trim()
        if (value.startsWith("http")) return value
        return try {
            base64Decode(value).trim().takeIf { it.startsWith("http") }
        } catch (_: Exception) {
            null
        }
    }

    private fun findString(node: Any?, key: String, httpOnly: Boolean): String? {
        when (node) {
            is JSONObject -> {
                val own = node.opt(key)
                if (own is String && (!httpOnly || own.startsWith("http"))) return own
                val keys = node.keys()
                while (keys.hasNext()) {
                    findString(node.opt(keys.next()), key, httpOnly)?.let { return it }
                }
            }

            is JSONArray -> for (i in 0 until node.length()) {
                findString(node.opt(i), key, httpOnly)?.let { return it }
            }
        }
        return null
    }

    private fun isHls(url: String, mime: String = ""): Boolean {
        return url.contains(".m3u8", true) ||
            url.contains("master.txt", true) ||
            mime.contains("mpegurl", true)
    }

    /** HLS: نحاول نفرّق الجودات من الـmaster، وإذا فشل نرجّع الرابط كما هو */
    private suspend fun emitMedia(
        source: String,
        mediaUrl: String,
        referer: String,
        mime: String,
        callback: (ExtractorLink) -> Unit
    ) {
        if (isHls(mediaUrl, mime)) {
            val variants = try {
                M3u8Helper.generateM3u8(
                    source = source,
                    streamUrl = mediaUrl,
                    referer = referer
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }

            if (variants.isNotEmpty()) {
                variants.forEach { callback(it) }
                return
            }

            callback(
                newExtractorLink(
                    source = source,
                    name = source,
                    url = mediaUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                    this.quality = Qualities.Unknown.value
                }
            )
            return
        }

        callback(
            newExtractorLink(
                source = source,
                name = source,
                url = mediaUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun load71stream(
        embedUrl: String,
        pageReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = fetchRetry(embedUrl, pageReferer) ?: return false
        val raw = response.document.selectFirst("#app")?.attr("data-page")?.takeIf { it.isNotBlank() }
            ?: return false

        val props = JSONObject(raw).optJSONObject("props") ?: return false
        val mediaUrl = findString(props, "url", true) ?: return false
        val mime = findString(props, "mime", false).orEmpty()

        emitMedia("71stream", mediaUrl, "https://71stream.one/", mime, callback)
        return true
    }

    private suspend fun loadUlt4vid(
        embedUrl: String,
        pageReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = fetchRetry(embedUrl, pageReferer) ?: return false
        val document = response.document

        val mediaUrl = (document.selectFirst("video#playbob-video[data-link]")
            ?: document.selectFirst("video[data-link]"))
            ?.attr("data-link")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: return false

        emitMedia("Ult4vid", mediaUrl, originOf(response.url), "", callback)
        return true
    }

    private suspend fun scrapeGeneric(
        embedUrl: String,
        pageReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = fetchRetry(embedUrl, pageReferer) ?: return false
        var html = response.text

        if (html.contains("eval(function(p,a,c,k,e")) {
            try {
                html += "\n" + getAndUnpack(html)
            } catch (_: Exception) {
            }
        }
        html = html.replace("\\/", "/")

        val finalUrl = response.url
        val origin = originOf(finalUrl)
        val label = hostOf(finalUrl).removePrefix("www.").substringBeforeLast('.')
            .ifBlank { "Server" }
            .replaceFirstChar { it.uppercase() }

        val absolute = Regex(
            """https?://[^\s"'<>\\]+?(?:\.m3u8|\.mp4|/master\.txt)(?:\?[^\s"'<>\\]*)?"""
        ).findAll(html).map { it.value }.toList()

        val relative = Regex("""["'](/[^"'\s<>]+\.m3u8[^"'\s<>]*)["']""")
            .findAll(html).map { origin.trimEnd('/') + it.groupValues[1] }.toList()

        var all = (absolute + relative).distinct()
        if (all.isEmpty()) return false

        // إذا لقينا master نكتفي بيه ونتجاهل playlists الفرعية (index-...)
        val masters = all.filter { it.contains("master", true) }
        if (masters.isNotEmpty()) all = masters

        all.forEach { emitMedia(label, it, origin, "", callback) }
        return true
    }

    private suspend fun loadOther(
        serverUrl: String,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val got = AtomicBoolean(false)
        val tracking: (ExtractorLink) -> Unit = { link ->
            got.set(true)
            callback(link)
        }

        try {
            loadExtractor(
                url = serverUrl,
                referer = pageReferer,
                subtitleCallback = subtitleCallback,
                callback = tracking
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        if (got.get()) return true
        return scrapeGeneric(serverUrl, pageReferer, callback)
    }

    private suspend fun extractServer(
        serverUrl: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val host = hostOf(serverUrl)
        return when {
            host.contains("71stream") -> load71stream(serverUrl, pageUrl, callback)
            host.contains("ult4vid") || host.contains("ultra4vid") ->
                loadUlt4vid(serverUrl, pageUrl, callback)

            else -> loadOther(serverUrl, pageUrl, subtitleCallback, callback)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = data.trim()
        if (!pageUrl.startsWith("http")) return false

        val document = (fetchRetry(pageUrl) ?: return false).document

        val servers = document
            .select("[data-etk-server-btn][data-etk-src]")
            .mapNotNull { decodeServerUrl(it.attr("data-etk-src")) }
            .distinct()

        if (servers.isEmpty()) return false

        val found = AtomicBoolean(false)
        val tracking: (ExtractorLink) -> Unit = { link ->
            found.set(true)
            callback(link)
        }

        // كل السيرفرات بالتوازي، وكل واحد له مهلة 30 ثانية؛ الفاشل ما يعطّلش الباقي
        coroutineScope {
            servers.map { server ->
                async {
                    try {
                        withTimeoutOrNull(30_000L) {
                            extractServer(server, pageUrl, subtitleCallback, tracking)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll()
        }

        return found.get()
    }
}
