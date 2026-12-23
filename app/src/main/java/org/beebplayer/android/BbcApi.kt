// SPDX-License-Identifier: GPL-3.0-or-later
// Discovery/request flow adapted from Beeb/get_iplayer; see NOTICE.md.
package org.beebplayer.android

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import android.util.Xml
import java.io.StringReader
import java.time.Instant
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class BbcApi(private val context: Context) {
    // One shared client per process: each OkHttpClient owns a connection pool
    // and dispatcher threads, so minting one per screen leaks them across
    // repeated plays on small-heap devices.
    val http: OkHttpClient get() = sharedHttp
    val vault = IdentityVault(context)
    companion object {
        internal val sharedHttp: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build() }
        private const val CHANNEL_THREADS = 5
        private const val CHANNEL_TIMEOUT_MS = 30_000L
        private const val LISTING_TIMEOUT_S = 15L
        private const val PROBE_TIMEOUT_S = 7L

        /**
         * Checks one HLS master. Playback gets the master itself, so ABR can step down on weak Wi-Fi; a master whose
         * 1080p rendition actually loads is preferred.
         */
        internal fun probeHd(master: String, get: (String) -> String): HdProbe {
            val text = get(master)
            if (!text.startsWith("#EXTM3U")) return HdProbe()
            val top = AdaptiveStreaming.hdTop(text, master)
            val best = Parsing.variants(text, master).firstOrNull { it.height in 1080 until 2160 }
                ?: return HdProbe(confirmed = text.contains("#EXTINF:"), no1080 = top != null, fallback = top)
            val loaded = runCatching { get(best.url).startsWith("#EXTM3U") }
            return HdProbe(confirmed = loaded.getOrDefault(false), fallback = top, shaky = loaded.isFailure)
        }

        /**
         * Runs [task] for every item on a small pool created for this call, returning results in input order.
         * A task that throws, or has not finished within [timeoutMs] overall, yields [fallback] for its item.
         * The pool is always shut down (interrupting stragglers); an interrupt of the caller propagates.
         */
        internal fun <T, R> parallelOrdered(items: List<T>, threads: Int, timeoutMs: Long, fallback: (T) -> R, task: (T) -> R): List<R> {
            if (items.isEmpty()) return emptyList()
            val counter = java.util.concurrent.atomic.AtomicInteger()
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(threads, items.size).coerceAtLeast(1)) { r ->
                Thread(r, "beeb-channels-" + counter.incrementAndGet()).apply { isDaemon = true }
            }
            try {
                val futures = pool.invokeAll(items.map { item -> java.util.concurrent.Callable { task(item) } }, timeoutMs, TimeUnit.MILLISECONDS)
                return futures.mapIndexed { i, f -> if (f.isCancelled) fallback(items[i]) else runCatching { f.get() }.getOrElse { fallback(items[i]) } }
            } finally { pool.shutdownNow() }
        }
    }
    fun get(url: String, client: OkHttpClient = http): String {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Request cancelled")
        require(url.startsWith("https://"))
        return text(client.newCall(Request.Builder().url(url).build()))
    }
    private fun text(call: okhttp3.Call): String = call.execute().use { response ->
        check(response.isSuccessful) { "BBC returned HTTP ${response.code}. Content or network access may be restricted." }
        response.body?.string() ?: error("Empty service response")
    }
    /** Requests with a total time limit each, all cancelled by [close] so that no worker thread outlives its search. */
    private inner class CallGroup(timeoutSeconds: Long) : AutoCloseable {
        private val client = http.newBuilder().callTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
        private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
        @Volatile private var closed = false
        fun get(url: String): String {
            require(url.startsWith("https://"))
            val call = client.newCall(Request.Builder().url(url).build())
            calls.add(call)
            if (closed) call.cancel()
            try { return text(call) } finally { calls.remove(call) }
        }
        override fun close() { closed = true; calls.forEach { it.cancel() } }
    }
    private fun bytes(url: String, limit: Int): ByteArray {
        require(url.startsWith("https://"))
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        http.newBuilder().callTimeout(6, TimeUnit.SECONDS).build().newCall(Request.Builder().url(url).build()).execute().use { r ->
            check(r.isSuccessful) { "Caption service unavailable" }
            val body = r.body ?: error("Empty caption response")
            require(body.contentLength() <= limit)
            body.byteStream().use { input ->
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while(true) { val n=input.read(buffer); if(n<0)break; require(out.size()+n<=limit); out.write(buffer,0,n) }
                return out.toByteArray()
            }
        }
    }
    private fun json(url: String) = JSONObject(get(url))
    var homeServedFromCache = false
        private set
    fun homeCacheTime(): Long = context.cacheDir.resolve("home-v1.json").let { if (it.exists()) it.lastModified() else 0L }
    fun home(): Home {
        val file = context.cacheDir.resolve("home-v1.json")
        return try { val html = get("https://www.bbc.co.uk/iplayer"); val parsed = Parsing.home(html); file.writeText(html); homeServedFromCache = false; parsed }
        catch (e: Exception) { if (file.exists()) { homeServedFromCache = true; Parsing.home(file.readText()) } else throw e }
    }
    fun genres() = json("https://ibl.api.bbc.co.uk/ibl/v1/categories").list("categories").filter { it.text("kind") == "genre" }.map { it.text("id") to it.text("title") }
    fun page(key: String, category: Boolean, number: Int): Page {
        require(key.matches(Regex("[a-z0-9-]+")) && number > 0)
        val path = if (category) "categories/$key/programmes" else "atoz/$key/programmes"
        val body = json("https://ibl.api.bbc.co.uk/ibl/v1/$path?page=$number&per_page=30").getJSONObject(if (category) "category_programmes" else "atoz_programmes")
        check(body.optInt("page") == number && body.optInt("per_page") in 1..30 && body.list("elements").size <= 30) { "Unexpected BBC catalogue page" }
        return Page(body.list("elements").map(Programme::show), number, maxOf(1, (body.optInt("count") + body.optInt("per_page") - 1) / body.optInt("per_page")))
    }
    fun episodes(show: Programme): List<Programme> {
        val result = linkedMapOf<String, Programme>(); val seen = mutableSetOf<String>(); var page = 1
        while (page <= 200) {
            val body = try { json("https://ibl.api.bbc.co.uk/ibl/v1/programmes/${Parsing.pid(show.id)}/episodes?page=$page&per_page=200").getJSONObject("programme_episodes") }
            catch (e: Exception) { if (page == 1) return listOf(episode(show.id)); throw e }
            check(body.optInt("page") == page && body.optInt("per_page") > 0) { "Unexpected episode pagination" }
            val newIds = body.list("elements").map { it.text("id") }.filter { seen.add(it) }
            val additions = body.list("elements").filter { PlaybackVersions.available(it).isNotEmpty() }.map(Programme::episode).filterNot { it.id in result }
            additions.forEach { result[it.id] = it }
            if (page * body.optInt("per_page") >= body.optInt("count")) return Parsing.ordered(result.values.toList())
            check(newIds.isNotEmpty()) { "Episode paging stopped early" }; page++
        }
        error("Programme has too many episode pages")
    }
    fun episode(id: String): Programme = Programme.episode(episodeJson(id))
    private fun episodeJson(id: String): JSONObject {
        val pid=Parsing.pid(id)
        return PlaybackVersions.episode(get("https://ibl.api.bbc.co.uk/ibl/v1/episodes/$pid"),pid)
    }
    fun channels(): List<Channel> {
        val list = json("https://ibl.api.bbc.co.uk/ibl/v1/channels").list("channels").filter { it.optBoolean("has_schedule") }.map { it.text("id") to it.text("title") }
        // Broadcasts are fetched concurrently (bounded) instead of N sequential requests; order is preserved
        // and any channel whose schedule fails or times out falls back to its bare name.
        return parallelOrdered(list, CHANNEL_THREADS, CHANNEL_TIMEOUT_MS, { (id, name) -> Channel(id, name) }) { (id, name) ->
            channel(id, name)
        }
    }
    /** What is on one channel now and next. Throws when its schedule cannot be fetched. */
    fun channel(id: String, name: String): Channel {
        require(id.matches(Regex("[a-z0-9_]+")))
        val slot = Parsing.broadcast(json("https://ibl.api.bbc.co.uk/ibl/v1/channels/$id/broadcasts?per_page=20").optJSONObject("broadcasts")?.list("elements").orEmpty(), Instant.now())
        val e = slot.current?.optJSONObject("episode")
        return Channel(id, name, e?.text("title") ?: name, artwork(e?.optJSONObject("images")), slot.nextTitle, slot.progress)
    }
    private fun selector(xml: String, kind: String): List<String> {
        val parser = Xml.newPullParser(); parser.setInput(StringReader(xml)); var matching = false; val urls = mutableListOf<String>()
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                if (parser.name == "media") matching = parser.getAttributeValue(null, "kind") == kind
                if (parser.name == "connection" && matching && (kind == "captions" || parser.getAttributeValue(null, "transferFormat") == "hls")) {
                    parser.getAttributeValue(null, "href")?.takeIf { it.startsWith("https://") }?.let(urls::add)
                }
            } else if (parser.eventType == XmlPullParser.END_TAG && parser.name == "media") matching = false
            parser.next()
        }
        return urls.distinct()
    }
    private fun probeDebug(message: String) { if(BuildConfig.DEBUG) context.filesDir.resolve("uhd-probe-debug.txt").appendText(message+"\n") }
    private fun listingUrl(version: String, set: String, selectorVersion: Int = 6) =
        "https://open.live.bbc.co.uk/mediaselector/$selectorVersion/select/version/2.0/mediaset/$set/vpid/$version/format/xml"
    private val hdListings = listOf(6 to "iptv-all", 6 to "pc", 5 to "iptv-all", 5 to "pc") // most preferred first
    /**
     * The best HD master of a programme version; see [HdPlan] for the order of preference. [onListing] receives the
     * most preferred listing that loaded, once, so stream() can reuse it for captions instead of requesting it again.
     */
    private fun hd(version: String, onListing: ((String) -> Unit)? = null): Stream {
        val xml = java.util.concurrent.atomic.AtomicReferenceArray<String>(hdListings.size)
        CallGroup(LISTING_TIMEOUT_S).use { listingCalls ->
            CallGroup(PROBE_TIMEOUT_S).use { probeCalls ->
                val search = HdSearch(
                    hdListings.size,
                    list = { i ->
                        val (api, set) = hdListings[i]
                        val text = listingCalls.get(listingUrl(version, set, api))
                        xml.set(i, text)
                        selector(text, "video")
                    },
                    probe = { master -> probeHd(master, probeCalls::get) },
                    onListing = { i -> onListing?.invoke(xml.get(i)) },
                )
                val master = try { search.run() } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException("Request cancelled")
                }
                return Stream(master ?: error(search.lastError?.message ?: "No compatible BBC stream returned"), version)
            }
        }
    }
    private fun liveStream(xml: String, master: String): Stream? {
        val text = get(master)
        if (!text.startsWith("#EXTM3U")) return null
        val captionUrls = selector(xml, "captions").filter { it.contains("\$Number\$") }
        val captions = runCatching { LiveCaptionResources.create(text, master, captionUrls, ::bytes) }.getOrNull()
        return Stream(captions?.masterUrl ?: master, liveCaptions = captions)
    }
    private fun uhd(p: Programme, client: OkHttpClient = vault.selectorClient(), details: JSONObject? = null): Stream {
        val versions = PlaybackVersions.available(details ?: episodeJson(p.id)).map { it.text("id") }
        for (id in versions) {
            val response = runCatching { JSONObject(get("https://securegate.iplayer.bbc.co.uk/mediaselector/6/select/version/2.0/vpid/${Parsing.pid(id)}/format/json/mediaset/iptv-uhd/proto/https", client)) }.onFailure {
                if(BuildConfig.DEBUG) probeDebug("Selector failed: "+it.javaClass.simpleName+" "+Regex("HTTP [0-9]{3}").find(it.message.orEmpty())?.value.orEmpty())
            }.getOrNull() ?: continue
            if(BuildConfig.DEBUG) probeDebug("Selector video heights: "+response.list("media").filter { it.text("kind")=="video" }.map {it.optInt("height")})
            for (video in response.list("media").filter { it.text("kind") == "video" && it.optInt("height") >= 2160 }) {
                for (connection in video.list("connection").filter { it.text("transferFormat") == "dash" }.sortedBy { it.optInt("priority", 99) }) {
                    val url = connection.text("href")
                    if (url.startsWith("https://")) {
                        val mpd = get(url)
                        check(!mpd.contains("ContentProtection") && !mpd.contains("type=\"dynamic\"")) { "Protected or dynamic UHD presentations are not supported" }
                        return Stream(url, id, true)
                    }
                }
            }
        }
        error("BBC returned no compatible UHD stream")
    }
    private fun bytes(url: String, maximum: Int, range: androidx.media3.exoplayer.dash.manifest.RangedUri? = null): ByteArray {
        require(url.startsWith("https://"))
        val request = Request.Builder().url(url)
        if (range != null && (range.start > 0 || range.length > 0)) {
            val end = if (range.length > 0) (range.start+range.length-1).toString() else ""
            request.header("Range", "bytes=${range.start}-$end")
        }
        return http.newCall(request.build()).execute().use { response ->
            check(response.isSuccessful && response.request.url.scheme == "https") { "UHD media could not be checked" }
            val input = response.body?.byteStream() ?: error("Empty UHD media response")
            input.use {
                val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
                while (true) { val n=it.read(buffer); if(n<0)break; check(output.size()+n<=maximum) { "UHD media check exceeded its size limit" }; output.write(buffer,0,n) }
                output.toByteArray()
            }
        }
    }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    internal fun verifyUhdSetup(client: OkHttpClient, check: () -> Unit): String {
        if(BuildConfig.DEBUG) context.filesDir.resolve("uhd-probe-debug.txt").writeText("Starting UHD probe\n")
        // Same bounded fallback as the tvOS setup: at most three known UHD programmes, two episodes each.
        val shows = CatalogueIndex.get(context).allUhd().take(3)
        for (show in shows) {
            check()
            val candidates = runCatching {
                val page=json("https://ibl.api.bbc.co.uk/ibl/v1/programmes/${Parsing.pid(show.id)}/episodes?page=1&per_page=24")
                page.getJSONObject("programme_episodes").list("elements").filter { PlaybackVersions.available(it).any { v -> v.optBoolean("uhd") } }.take(2).map(Programme::episode)
            }.getOrElse { runCatching { listOf(episode(show.id)) }.getOrDefault(emptyList()) }
            if(BuildConfig.DEBUG) probeDebug("Candidates: "+candidates.size)
            for (p in candidates) {
                check()
                var stage="selector"
                val ok=runCatching {
                    val stream=uhd(p,client);check();stage="manifest"
                    val data=bytes(stream.url,4_000_000)
                    val manifest=androidx.media3.exoplayer.dash.manifest.DashManifestParser().parse(android.net.Uri.parse(stream.url),data.inputStream())
                    require(!manifest.dynamic && manifest.periodCount>0)
                    if(BuildConfig.DEBUG) probeDebug("Manifest representations: "+manifest.getPeriod(0).adaptationSets.flatMap {it.representations}.map {"${it.format.height}/${it.format.codecs}"})
                    for (adaptation in manifest.getPeriod(0).adaptationSets) for (representation in adaptation.representations) {
                        val f=representation.format
                        if(f.height<2160 || f.drmInitData!=null || !(f.codecs.orEmpty().startsWith("hvc1") || f.codecs.orEmpty().startsWith("hev1") || f.sampleMimeType=="video/hevc")) continue
                        val init=representation.initializationUri ?: continue
                        val reference=init.resolveUriString(representation.baseUrls.first().url)
                        stage="initialization";check(); val initialization=bytes(Parsing.resolve(reference,stream.url),2_000_000,init)
                        if(BuildConfig.DEBUG) probeDebug("HLG initialization: "+UhdSignalling.hlg(initialization))
                        if (UhdSignalling.hlg(initialization)) return show.title
                    }
                    false
                }.onFailure { if(BuildConfig.DEBUG) probeDebug("$stage failed: "+it.javaClass.simpleName+" "+Regex("HTTP [0-9]{3}").find(it.message.orEmpty())?.value.orEmpty()) }.getOrDefault(false)
                check()
                if(ok) return show.title
            }
        }
        error("BBC did not return a verifiable 4K HLG stream. Your existing UHD setup has been kept. Please try again later.")
    }
    /**
     * Resolves a programme with as few sequential requests as possible:
     * the episode JSON is fetched once (metadata, UHD versions and skips), and
     * captions are fetched in the background while the video stream resolves,
     * reusing the mediaselector listing hd() already downloaded when it can.
     */
    fun stream(p: Programme, allowUhd: Boolean): Stream {
        val details = episodeJson(p.id)
        val fresh = Programme.episode(details)
        CaptionPrefetch(fetch = ::captionFile).use { captions ->
            val source = if (allowUhd && vault.configured()) {
                // Captions come from the HD listing; start them alongside the UHD attempt.
                captions.start(fresh.version)
                runCatching { uhd(fresh, details = details) }.getOrNull() ?: hd(fresh.version)
            } else hd(fresh.version) { xml -> captions.start(fresh.version, xml) }
            val v = details.list("versions").firstOrNull { it.text("id") == source.version }
            return source.copy(caption = captions.result(source.version), skips = v?.let(Skip::parse).orEmpty())
        }
    }
    // Optional captions: any failure here yields "" (via CaptionPrefetch) and never aborts playback.
    private fun captionFile(version: String, listingXml: String?): String {
        val url = selector(listingXml ?: get(listingUrl(version, "iptv-all")), "captions").firstOrNull() ?: return ""
        val ttml = get(url); require(ttml.length < 4_000_000 && ttml.contains("<tt"))
        // Playback may have started without these captions; do not rewrite a file a later play could be reading.
        if (Thread.currentThread().isInterrupted) return ""
        val file = context.cacheDir.resolve("captions-${Parsing.pid(version)}.ttml"); file.writeText(ttml); return file.toURI().toString()
    }
    /** A live channel plays from the first master that loads, trying the listings in order. */
    fun live(id: String): Stream {
        require(id.matches(Regex("[a-z0-9_]+")))
        var last: Exception? = null
        for ((api, set) in hdListings) {
            try {
                val xml = get(listingUrl(id, set, api))
                for (master in selector(xml, "video")) {
                    try { liveStream(xml, master)?.let { return it } } catch (e: Exception) { last = e }
                }
            } catch (e: Exception) { last = e }
        }
        error(last?.message ?: "No compatible BBC stream returned")
    }
}
