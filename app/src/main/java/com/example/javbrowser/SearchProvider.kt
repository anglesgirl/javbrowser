package com.example.javbrowser

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.concurrent.TimeUnit

interface SearchProvider {
    val site: SearchSite
    /** Worker-only; attempt ID is supplied by the session and cancellation owns the real resources. */
    fun search(request: SearchRequest, pageToken: String? = null,
               attemptId: String = java.util.UUID.randomUUID().toString(),
               cancellation: SearchCancellation = SearchCancellation()): SiteSearchResult
}

data class SearchParserRules(val links: String, val card: String, val detailPath: Regex,
                             val empty: String, val browserFallback: Boolean = false)

/** Shared mechanics only. Each site owns its selectors and accepted detail paths in its own file. */
open class SiteHtmlSearchProvider(override val site: SearchSite,
                                 private val rules: SearchParserRules,
                                 private val fetchHtml: (String, SearchCancellation) -> SearchHttpResponse,
                                 private val renderHtml: (String, SearchCancellation) -> SearchHttpResponse) : SearchProvider {
    constructor(site: SearchSite, context: Context, rules: SearchParserRules) : this(site, rules,
        { url, cancellation -> SearchHttpFetcher().fetch(url, cancellation, site) },
        SearchWebViewFetcher(context).let { browser ->
            { url, cancellation -> browser.fetchBlocking(url, site, rules, cancellation) }
        })
    override fun search(request: SearchRequest, pageToken: String?, attemptId: String,
                        cancellation: SearchCancellation): SiteSearchResult {
        val url = site.buildSearchUrl(request.normalizedQuery, pageToken)
        fun error(status: SearchStatus, code: String) =
            SiteSearchResult(request.requestId, site.id, attemptId, status, errorCode = code,
                message = SearchFailure.zh(code), diagnostic = "phase=HTTP host=" + url.toHttpUrlOrNull()?.host)
        // 搜尋網址未通過核准網域/連接埠檢查：還沒發任何網路請求就直接失敗。
        // 記一筆傳輸日誌，否則使用者只看到「沒網、沒日誌」，無從判斷是網址/網域設定問題。
        if (!SearchResultNormalizer.validUrl(url, site)) {
            NetworkLogStore.add(NetworkLogEntry(System.currentTimeMillis(),
                url.toHttpUrlOrNull()?.host.orEmpty(), "Validation", false, null,
                "INVALID_SEARCH_URL", ""))
            return error(SearchStatus.PARSE_ERROR, "INVALID_SEARCH_URL")
        }
        try {
            cancellation.check()
            val started = System.nanoTime()
            val response = fetchHtml(url, cancellation)
            cancellation.check()
            var parsed = SearchHtmlParser(site, rules).parse(request, attemptId, response)
            if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) > 15_000)
                return error(SearchStatus.TIMEOUT, "HTTP_DEADLINE")
            // Interactive verification is never automated; the user opens the original site.
            // 浏览模式（首页）用的还是搜索页的选择器，首页卡片结构不同时原生解析
            // 常常只剩一两条；这时也走一次 WebView 渲染兜底，JS 展开后的卡片常能补全。
            // 渲染失败不丢原结果（薄但真实），渲染出空也不覆盖原有条目。
            val browseTooFew = request.runMode == SearchRunMode.BROWSE &&
                parsed.status == SearchStatus.SUCCESS && parsed.items.size < 4
            if (rules.browserFallback && (parsed.status == SearchStatus.PARSE_ERROR ||
                    parsed.status in setOf(SearchStatus.SUCCESS, SearchStatus.EMPTY) && parsed.pageState == SearchPageState.UNSUPPORTED ||
                    browseTooFew) &&
                SearchResultNormalizer.validUrl(response.finalUrl, site)) {
                // 渲染失败不丢原结果（薄但真实）；取消仍要透传，不能被兜底吞掉。
                val renderedResult: SiteSearchResult? = try {
                    val rendered = renderHtml(response.finalUrl, cancellation)
                    cancellation.check()
                    SearchHtmlParser(site, rules).parse(request, attemptId, rendered)
                } catch (e: InterruptedException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (renderedResult != null) {
                    val renderedBetter = renderedResult.status == SearchStatus.SUCCESS &&
                        renderedResult.items.size > parsed.items.size
                    val renderedEmptyOk = renderedResult.status == SearchStatus.EMPTY &&
                        parsed.status != SearchStatus.SUCCESS
                    // If the initial HTML was unparseable and yielded no items, a rendered
                    // challenge/transport/timeout is more specific than that generic parse error.
                    // Do not let it replace a confirmed empty page or any real HTTP results.
                    val renderedFailureIsMoreSpecific = parsed.status == SearchStatus.PARSE_ERROR &&
                        parsed.items.isEmpty() && renderedResult.status in setOf(
                            SearchStatus.NEEDS_USER_ACTION, SearchStatus.NETWORK_ERROR,
                            SearchStatus.TIMEOUT, SearchStatus.UNSUPPORTED, SearchStatus.CANCELLED)
                    parsed = if (renderedBetter || renderedEmptyOk || renderedFailureIsMoreSpecific) {
                        renderedResult.copy(
                            diagnostic = "phase=WebView " + renderedResult.diagnostic + " httpCode=" + parsed.errorCode)
                    } else {
                        // 渲染没赢过原生解析：留着原结果，只在诊断里记一笔，不把
                        // 状态改成渲染那边的 EMPTY/错误，避免薄结果被空结果盖掉。
                        parsed.copy(diagnostic = parsed.diagnostic +
                            " webviewTried=" + renderedResult.status.name)
                    }
                }
            }
            return parsed
        } catch (e: InterruptedException) {
            throw e
        } catch (_: java.io.InterruptedIOException) {
            cancellation.check()
            return error(SearchStatus.TIMEOUT, "HTTP_TIMEOUT")
        } catch (cause: java.io.IOException) {
            cancellation.check()
            return error(SearchStatus.NETWORK_ERROR, SearchFailure.code(cause))
        } catch (_: Exception) {
            cancellation.check()
            return error(SearchStatus.PARSE_ERROR, "PARSER_EXCEPTION")
        }
    }
}

/** Pure HTML parsing: it can be tested using sanitised, non-content structural fixtures. */
class SearchHtmlParser(private val site: SearchSite, private val rules: SearchParserRules) {
    fun parse(request: SearchRequest, attempt: String, response: SearchHttpResponse): SiteSearchResult {
        var diagnostic = "host=" + response.finalUrl.toHttpUrlOrNull()?.host +
            " http=" + response.statusCode + " chars=" + response.body.length
        var pageState = SearchPageState.UNKNOWN
        var fingerprint: String? = null
        fun result(status: SearchStatus, items: List<SearchItem> = emptyList(), next: String? = null,
                   code: String? = null, message: String? = null) = SiteSearchResult(
            request.requestId, site.id, attempt, status, items, next, code,
            message ?: code?.let(SearchFailure::zh),
            retryAfterUntil = response.retryAfterUntil, diagnostic = diagnostic,
            pageState = pageState, pageFingerprint = fingerprint)
        response.transportError?.let { return result(if (it == "HTTP_TIMEOUT") SearchStatus.TIMEOUT else SearchStatus.NETWORK_ERROR, code = it) }
        val document = Jsoup.parse(response.body, response.finalUrl)
        if (response.statusCode == 499) return result(SearchStatus.CANCELLED)
        // Check challenge evidence before HTTP errors: CF may respond with 200, 403 or 503.
        val hasCards = document.select(rules.links).any { anchor ->
            val href = anchor.absUrl("href")
            SearchPageClassifier.visible(anchor) && anchor.closest("nav, .advertisement") == null &&
                SearchResultNormalizer.validUrl(href, site) &&
                rules.detailPath.matches(href.toHttpUrlOrNull()?.encodedPath.orEmpty()) &&
                (anchor.text().isNotBlank() || anchor.attr("title").isNotBlank() || anchor.select("img[alt]").isNotEmpty())
        }
        SearchPageClassifier.blocked(response, document, hasCards)?.let {
            diagnostic += " evidence=" + it.evidence
            return result(SearchStatus.NEEDS_USER_ACTION, code = it.code)
        }
        if (response.statusCode == 598) return result(SearchStatus.TIMEOUT, code = "DOM_TIMEOUT")
        if (response.statusCode !in 200..299)
            return result(SearchStatus.NETWORK_ERROR, code = "HTTP_" + response.statusCode,
                message = if (response.statusCode == 429) "網站暫時限制查詢，請稍後重試" else "網站連線失敗")
        if (!SearchResultNormalizer.validUrl(response.finalUrl, site))
            return result(SearchStatus.PARSE_ERROR, code = "UNEXPECTED_HOST")
        if (response.contentType != null && !response.contentType.contains("html", true))
            return result(SearchStatus.PARSE_ERROR, code = "UNSUPPORTED_CONTENT_TYPE")
        if (SearchPageClassifier.confirmedEmpty(document, rules)) {
            pageState = SearchPageState.END_REPORTED
            diagnostic += " evidence=explicit-empty-message"
            return result(SearchStatus.EMPTY, code = "NO_RESULTS")
        }
        val candidates = document.select(rules.links)
        val appShell = document.select("app-root, my-app, [ng-version], #__next, #__nuxt").isNotEmpty()
        if (candidates.isEmpty()) {
            diagnostic += " anchors=" + document.select("a[href]").size +
                " scripts=" + document.select("script[src]").size + " appShell=" + appShell +
                " rendered=" + response.rendered
            diagnostic += " baseHost=" + (document.selectFirst("base[href]")?.absUrl("href")?.toHttpUrlOrNull()?.host ?: "none")
            val localAnchors = document.select("a[href]").toList().filter { anchor -> SearchResultNormalizer.validUrl(anchor.absUrl("href"), site) }
            diagnostic += " sameHostAnchors=" + localAnchors.size
            diagnostic += " knownDetailLinks=" + localAnchors.count {
                rules.detailPath.matches(it.absUrl("href").toHttpUrlOrNull()?.encodedPath.orEmpty())
            }
            diagnostic += " pageRoutes=" + localAnchors.mapNotNull { it.absUrl("href").toHttpUrlOrNull() }
                .map { safeRoute(it.pathSegments) }.groupingBy { it }.eachCount().entries
                .sortedByDescending { it.value }.take(6).joinToString(",") { it.key + "=" + it.value }
        }
        var rejectedHost = 0
        var rejectedPath = 0
        var rejectedChrome = 0
        val anchors = candidates.filter { anchor ->
            val href = anchor.absUrl("href")
            val path = href.toHttpUrlOrNull()?.encodedPath.orEmpty()
            val card = anchor.closest(rules.card)
            val inChrome = anchor.parents().any { ancestor ->
                ancestor.tagName() == "nav" || ancestor.hasClass("advertisement") ||
                    (ancestor.tagName() in listOf("header", "footer") &&
                        (card == null || ancestor == card || ancestor in card.parents()))
            }
            when {
                !SearchPageClassifier.visible(anchor) -> { rejectedChrome++; false }
                !SearchResultNormalizer.validUrl(href, site) -> { rejectedHost++; false }
                !rules.detailPath.matches(path) -> { rejectedPath++; false }
                inChrome -> { rejectedChrome++; false }
                else -> true
            }
        }
        val raw = anchors.mapIndexedNotNull { index, anchor -> rawItem(anchor, index) }
        diagnostic += " selected=" + candidates.size + " detail=" + anchors.size + " titled=" + raw.size
        diagnostic += " rejectedHost=" + rejectedHost + " rejectedPath=" + rejectedPath + " rejectedChrome=" + rejectedChrome
        if (rejectedHost > 0 || rejectedPath > 0) {
            // Route shapes are redacted: no titles, identifiers, queries, or complete URLs.
            diagnostic += " linkHosts=" + candidates.mapNotNull { it.absUrl("href").toHttpUrlOrNull()?.host }.distinct().take(3).joinToString(",")
            diagnostic += " routes=" + candidates.mapNotNull { it.absUrl("href").toHttpUrlOrNull() }.map { url ->
                safeRoute(url.pathSegments)
            }.distinct().take(3).joinToString(",")
        }
        if (raw.isEmpty()) {
            val error = when {
                candidates.isEmpty() && appShell -> "DYNAMIC_RESULTS_NOT_READY"
                candidates.isEmpty() -> "RESULT_CONTAINER_NOT_FOUND"
                anchors.isEmpty() -> "DETAIL_LINKS_REJECTED"
                else -> "CARD_DATA_MISSING"
            }
            return result(if (error == "DYNAMIC_RESULTS_NOT_READY" && response.rendered)
                SearchStatus.TIMEOUT else SearchStatus.PARSE_ERROR, code = error)
        }
        val items = SearchResultNormalizer.normalize(site, request, raw)
        val identity = raw.mapNotNull { SearchResultNormalizer.canonicalUrl(it.detailUrl) }.distinct().sorted().joinToString("\n")
        fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        if (items.isEmpty() && request.mode == SearchMode.CODE && raw.all { it.code == null })
            return result(SearchStatus.PARSE_ERROR, code = "CODE_NOT_IDENTIFIED")
        val pagination = SearchPagination.detect(document, response.finalUrl, site)
        pageState = if (raw.mapNotNull { SearchResultNormalizer.canonicalUrl(it.detailUrl) }.distinct().size > SearchPagingPolicy.PAGE_ITEMS)
            SearchPageState.PAGE_ITEM_LIMIT else pagination.state
        diagnostic += " pagination=" + pageState
        val next = pagination.next
        return result(if (items.isEmpty()) SearchStatus.EMPTY else SearchStatus.SUCCESS, items, next,
            code = if (items.isEmpty()) "NO_EXACT_MATCH" else null)
    }
    private fun rawItem(anchor: Element, index: Int): SearchResultNormalizer.RawItem? {
        val card = anchor.closest(rules.card) ?: boundedCard(anchor)
        val href = anchor.absUrl("href")
        // Read only this card, never the containing result list.
        // Section headers ("大家都在搜" etc.) leak in through the card's
        // h2-h4 when the anchor sits in a trending/section block instead
        // of a real video card (Whos.tv homepage browse). A known header
        // is never a video title: skip it and fall through to img alt /
        // link text, so the item gets its real title (or is dropped).
        val title = sequenceOf(anchor.attr("title"),
            card.select(".title, .video-title, .video-name, .content-title, h2, h3, h4").text(),
            anchor.select("img[alt]").attr("alt"), card.select("img[alt]").attr("alt"), anchor.text())
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !isSectionHeader(it) } ?: return null
        val image = card.select("img").firstOrNull()
        val cover = image?.let { img ->
            listOf("data-src", "data-original", "src").map { img.absUrl(it) }.firstOrNull { it.toHttpUrlOrNull() != null }
        } ?: card.select(".videoBox-cover[style]").firstOrNull()?.let { element ->
            Regex("url\\(['\"]?([^)'\"]+)").find(element.attr("style"))?.groupValues?.get(1)
                ?.let { runCatching { java.net.URI(element.baseUri()).resolve(it).toString() }.getOrNull() }
                ?.takeIf { it.toHttpUrlOrNull() != null }
        } ?: backgroundImageCover(card)
        val evidence = title + " " + href
        val tags = buildList {
            if (evidence.contains("中文字幕") || evidence.contains("中文")) add("中文字幕")
            if (evidence.contains("uncensored", true) || evidence.contains("無碼")) add("無碼")
            if (Regex("(?i)(?<![a-z0-9])4k(?![a-z0-9])").containsMatchIn(evidence)) add("4K")
        }
        return SearchResultNormalizer.RawItem(title, href, cover,
            SearchQueryNormalizer.extractCode(
                if (site.parserKind == SearchParserKind.ROU_VIDEO) card.select("span.truncate").text() else "",
                title, href), tags, index)
    }

    /** 通用栏目标题，绝不能当成片名（Whos.tv 首页「大家都在搜」之类）。 */
    private fun isSectionHeader(text: String): Boolean {
        return text.trim() in setOf(
            "大家都在搜", "热门搜索", "热门推荐", "正在热播", "最新上架", "最新视频",
            "排行榜", "猜你喜欢", "相关推荐", "更多视频", "全部视频", "热门视频",
            "精选推荐", "编辑推荐", "今日热门", "本周热门", "最新发布",
            "Trending", "Trending Now", "Popular", "Recommended", "Latest Videos",
        )
    }

    private fun safeRoute(segments: List<String>): String = "/" + segments.filter { it.isNotBlank() }.map { segment ->
        when {
            segment in setOf("video", "videos", "watch", "en", "zh", "post", "w", "play", "detail", "search", "category") -> segment
            segment.all(Char::isDigit) -> ":id"
            else -> ":slug"
        }
    }.joinToString("/")

    private fun boundedCard(anchor: Element): Element {
        var card = anchor
        repeat(3) {
            val parent = card.parent() ?: return card
            if (parent.tagName() in setOf("body", "html", "main", "nav", "header", "footer")) return card
            val targets = parent.select(rules.links).map { it.absUrl("href") }
                .filter { SearchResultNormalizer.validUrl(it, site) }
                .mapNotNull(SearchResultNormalizer::canonicalUrl).distinct()
            // Only climb within one result. Never borrow a neighbouring card's title.
            if (targets.size != 1) return card
            card = parent
        }
        return card
    }

    /**
     * 封面兜底：有些站把海报画成 div 的 background-image（懒加载 / CSS 图），
     * 卡片里没有 <img>，只认 img 就会丢封面、整张卡只剩灰块。
     * 在卡片本身及后代里找带 background-image 的 style，类名像封面/缩略图的优先；
     * 只读本卡，不碰相邻卡片。相对地址按页面基址解析，无效地址跳过。
     */
    private fun backgroundImageCover(card: Element): String? {
        val urlRe = Regex("background-image\\s*:\\s*url\\(['\"]?([^)'\"]+)")
        // select() 只含后代，卡片本身的 style 也要算进去。
        val candidates = listOf(card) + card.select("[style]")
        val ordered = candidates.sortedBy { el ->
            val cls = el.className().lowercase()
            if (cls.contains("cover") || cls.contains("thumb") || cls.contains("poster") ||
                cls.contains("image") || cls.contains("preview")) 0 else 1
        }
        for (el in ordered) {
            val url = urlRe.find(el.attr("style"))?.groupValues?.get(1) ?: continue
            val resolved = runCatching { java.net.URI(el.baseUri()).resolve(url).toString() }.getOrNull()
                ?.takeIf { it.toHttpUrlOrNull() != null } ?: continue
            return resolved
        }
        return null
    }
}

object SearchProviderFactory {
    fun create(context: Context): Map<String, SearchProvider> = SearchSiteRegistry.sites(context).associate { site ->
        site.id to when (site.parserKind) {
            SearchParserKind.MISSAV -> MissavSearchProvider(context, site)
            SearchParserKind.JABLE -> JableSearchProvider(context, site)
            SearchParserKind.AVJOY -> AvjoySearchProvider(context, site)
            SearchParserKind.PIGAV -> PigavSearchProvider(context, site)
            SearchParserKind.AVTODAY -> AvtodaySearchProvider(context, site)
            SearchParserKind.JAVHD -> JavhdSearchProvider(context, site)
            SearchParserKind.SEVEN_MM_TV -> SevenMmTvSearchProvider(context, site)
            SearchParserKind.AVPLE -> AvpleSearchProvider(context, site)
            SearchParserKind.WHOS -> WhosSearchProvider(context, site)
            SearchParserKind.JAVDAY -> JavdaySearchProvider(context, site)
            SearchParserKind.SUPJAV -> SupjavSearchProvider(context, site)
            SearchParserKind.JAVRATE -> JavrateSearchProvider(context, site)
            SearchParserKind.HENTAIMAMA -> HentaimamaSearchProvider(context, site)
            SearchParserKind.ROU_VIDEO, SearchParserKind.ROU_SERIES -> RouSearchProvider(context, site)
            // RULES 是规则中心拉 rules.json 用的合成站点，不在注册表里，
            // 永远到不了这里；加分支只为满足 exhaustive when。
            SearchParserKind.RULES -> throw IllegalStateException("RULES is not a search provider")
        }
    }
}
