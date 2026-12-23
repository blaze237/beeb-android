// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.io.File

/**
 * Programme-art loader. Requests are lazy: nothing is fetched or decoded until the ImageView is
 * attached and near the viewport (re-checked on layout/scroll, at most once per frame). Detaching a view cancels its queued
 * work, identical URLs share one in-flight job, and the newest requests run first. Bitmaps are
 * subsampled to the view size and decoded as RGB_565 (BBC artwork is opaque); the disk cache keeps
 * the original bytes. Failures are remembered for a minute, so scrolling past missing art does not hammer the network.
 */
internal object Images {
    private const val DISK_NAME = "images"
    private const val MAX_BYTES = 4_000_000
    private const val MAX_FILES = 200
    private const val FAILURE_TTL_MS = 60_000L
    // LIFO queue: the most recently requested (i.e. currently visible) art is decoded first.
    private val executor = java.util.concurrent.ThreadPoolExecutor(4, 4, 30, java.util.concurrent.TimeUnit.SECONDS,
        object : java.util.concurrent.LinkedBlockingDeque<Runnable>() { override fun offer(e: Runnable) = offerFirst(e) })
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cache: LruCache<String, Bitmap>? = null
    private val failed = FailedUrls(FAILURE_TTL_MS, android.os.SystemClock::elapsedRealtime)
    // Views showing the failure tile, so retryFailed() can reload them. Weak: a destroyed screen's views just vanish.
    private val failedViews: MutableSet<ImageView> = java.util.Collections.newSetFromMap(java.util.WeakHashMap()) // main thread only
    private val watchers = HashMap<View, Watcher>() // by window root; main thread only
    private val jobs = HashMap<String, Job>() // guarded by itself
    private var placeholder: Bitmap? = null
    private var failureTile: Bitmap? = null

    private class Job(val url: String) {
        val waiters = LinkedHashSet<Binding>()
        var future: java.util.concurrent.Future<*>? = null
        var started = false
        var width = 0
        var height = 0
    }

    /** Tag of a view showing the failure tile. */
    private class Failure(val api: BbcApi, val url: String)

    /**
     * The scroll/layout listener of one window, shared by all its pending requests. Events only mark the window
     * dirty; the requests are checked once in the next frame. It exists only while something is pending, and views
     * leave it when they are detached, so it never outlives its activity. Main thread only.
     */
    private class Watcher(private val root: View) : android.view.ViewTreeObserver.OnScrollChangedListener,
        android.view.ViewTreeObserver.OnGlobalLayoutListener, android.view.Choreographer.FrameCallback {
        private val pending = LinkedHashSet<Binding>()
        private var observer: android.view.ViewTreeObserver? = null
        private var scheduled = false

        fun add(binding: Binding) {
            pending.add(binding)
            // An attached view's observer is its window's, which lasts until detach; replace it if it died anyway.
            if (observer?.isAlive != true) {
                observer = binding.target.viewTreeObserver.also {
                    it.addOnScrollChangedListener(this); it.addOnGlobalLayoutListener(this)
                }
            }
            schedule()
        }
        fun remove(binding: Binding) {
            if (!pending.remove(binding) || pending.isNotEmpty()) return
            observer?.takeIf { it.isAlive }?.let {
                it.removeOnScrollChangedListener(this); it.removeOnGlobalLayoutListener(this)
            }
            observer = null
            android.view.Choreographer.getInstance().removeFrameCallback(this)
            scheduled = false
            if (watchers[root] === this) watchers.remove(root)
        }
        override fun onScrollChanged() = schedule()
        override fun onGlobalLayout() = schedule()
        private fun schedule() {
            if (scheduled) return
            scheduled = true
            android.view.Choreographer.getInstance().postFrameCallback(this)
        }
        override fun doFrame(frameTimeNanos: Long) {
            scheduled = false
            pending.toList().forEach { it.check() } // a request that starts removes itself
        }
    }

    /** One pending request for one ImageView; lives until the art is delivered or the view is rebound. */
    private class Binding(val api: BbcApi, val url: String, val target: ImageView) : View.OnAttachStateChangeListener {
        private var watcher: Watcher? = null
        var job: Job? = null
        var done = false
        fun start() {
            target.addOnAttachStateChangeListener(this)
            if (target.isAttachedToWindow) onViewAttachedToWindow(target)
        }
        override fun onViewAttachedToWindow(v: View) {
            if (done || job != null || watcher != null) return
            val root = target.rootView
            watcher = watchers.getOrPut(root) { Watcher(root) }.also { it.add(this) }
        }
        override fun onViewDetachedFromWindow(v: View) {
            unwatch()
            job?.let { leave(it, this) }; job = null
        }
        fun check() {
            if (done || job != null || target.tag != url || !target.isAttachedToWindow || !onScreen(target)) return
            unwatch()
            val metrics = target.resources.displayMetrics
            val w = target.width.takeIf { it > 0 } ?: metrics.widthPixels
            val h = target.height.takeIf { it > 0 } ?: (w * 9 / 16)
            job = enqueue(this, w, h)
        }
        private fun unwatch() { watcher?.remove(this); watcher = null }
        fun dispose() {
            done = true; unwatch(); target.removeOnAttachStateChangeListener(this)
            job?.let { leave(it, this) }; job = null
            if (target.getTag(R.id.beeb_image_request) === this) target.setTag(R.id.beeb_image_request, null)
        }
    }

    private fun onScreen(view: View): Boolean {
        if (!view.isShown) return false
        val root = view.rootView; val location = IntArray(2); view.getLocationInWindow(location)
        return ImageSizing.nearViewport(location[0], location[1], view.width, view.height, root.width, root.height, root.width / 2, root.height / 2)
    }

    private fun memory(context: Context? = null): LruCache<String, Bitmap>? {
        cache?.let { return it }
        if (context == null) return null
        synchronized(this) {
            cache?.let { return it }
            val memoryClass = (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.memoryClass ?: 64
            return object : LruCache<String, Bitmap>(ImageSizing.cacheKiB(memoryClass)) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024 }.also {
                cache = it
                context.applicationContext.registerComponentCallbacks(memoryPressure) // once: the cache is created once
            }
        }
    }
    private val memoryPressure = object : android.content.ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            val cache = cache ?: return
            val keep = ImageSizing.keepKiB(level, cache.maxSize())
            if (cache.size() > keep) cache.trimToSize(keep)
        }
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() { cache?.evictAll() }
        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
    }

    @Synchronized private fun placeholderTile(): Bitmap = placeholder ?: tile(null).also { placeholder = it }
    @Synchronized private fun failureBitmap(): Bitmap = failureTile ?: tile("Artwork unavailable").also { failureTile = it }
    private fun tile(text: String?): Bitmap {
        val bitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(if (text == null) 0xFF24212A.toInt() else 0xFF2B2531.toInt())
        if (text != null) canvas.drawText(text, 320f, 192f, android.graphics.Paint().apply {
            color = 0xFFB6B2C0.toInt(); textSize = 34f; textAlign = android.graphics.Paint.Align.CENTER; isAntiAlias = true
        })
        return bitmap
    }
    private fun diskFile(context: Context, url: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return File(File(context.cacheDir, DISK_NAME), digest.joinToString("") { "%02x".format(it) } + ".img")
    }
    private fun trim(context: Context) {
        val files = File(context.cacheDir, DISK_NAME).listFiles()?.sortedBy { it.lastModified() } ?: return
        if (files.size > MAX_FILES) files.take(files.size - MAX_FILES).forEach { runCatching { it.delete() } }
    }
    private fun fetch(api: BbcApi, url: String): ByteArray? = runCatching {
        api.http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            r.body?.byteStream()?.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) { val n = input.read(buffer); if (n < 0) break; if (out.size() + n > MAX_BYTES) return@use null; out.write(buffer, 0, n) }
                out.toByteArray()
            }
        }
    }.getOrNull()
    /** Decodes subsampled to roughly [width] x [height]; opaque JPEG art decodes as RGB_565 (PNGs with alpha stay ARGB). */
    private fun decode(width: Int, height: Int, read: (BitmapFactory.Options) -> Bitmap?): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        read(bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        read(BitmapFactory.Options().apply {
            inSampleSize = ImageSizing.sampleSize(bounds.outWidth, bounds.outHeight, width, height)
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }.getOrNull()

    private fun enqueue(binding: Binding, width: Int, height: Int): Job = synchronized(jobs) {
        val job = jobs.getOrPut(binding.url) {
            val context = binding.target.context.applicationContext
            Job(binding.url).also { created -> created.future = executor.submit { run(binding.api, context, created) } }
        }
        job.waiters.add(binding)
        job.width = maxOf(job.width, width); job.height = maxOf(job.height, height)
        job
    }
    private fun leave(job: Job, binding: Binding) = synchronized(jobs) {
        job.waiters.remove(binding)
        if (job.waiters.isEmpty() && !job.started) {
            if (jobs[job.url] === job) jobs.remove(job.url)
            job.future?.let { it.cancel(false); (it as? Runnable)?.let(executor::remove) }
        }
    }
    /** Marks the job started if anyone still wants it; returns the decode size, or null when abandoned. */
    private fun claim(job: Job, starting: Boolean): Pair<Int, Int>? = synchronized(jobs) {
        if (job.waiters.isEmpty()) { if (jobs[job.url] === job) jobs.remove(job.url); return null }
        if (starting) job.started = true
        job.width to job.height
    }
    private fun run(api: BbcApi, context: Context, job: Job) {
        val url = job.url
        if (claim(job, starting = true) == null) return
        val disk = diskFile(context, url)
        var bitmap: Bitmap? = null
        var abandoned = false
        if (disk.exists()) {
            val size = claim(job, false)
            if (size == null) abandoned = true
            else bitmap = decode(size.first, size.second) { BitmapFactory.decodeFile(disk.absolutePath, it) }
        }
        if (bitmap == null && !abandoned) {
            val bytes = fetch(api, url)
            if (bytes != null) runCatching { disk.parentFile?.mkdirs(); disk.writeBytes(bytes); trim(context) }
            val size = claim(job, false)
            if (size == null) abandoned = true
            else bitmap = bytes?.let { decode(size.first, size.second) { options -> BitmapFactory.decodeByteArray(it, 0, it.size, options) } }
        }
        val waiters = synchronized(jobs) { if (jobs[url] === job) jobs.remove(url); job.waiters.toList().also { job.waiters.clear() } }
        if (abandoned) return
        if (bitmap != null) { failed.remove(url); memory()?.put(url, bitmap) } else failed.add(url)
        main.post {
            waiters.forEach { b ->
                val wanted = !b.done && b.target.tag == url
                b.job = null; b.dispose()
                if (wanted && bitmap != null) b.target.setImageBitmap(bitmap)
                else if (wanted) showFailure(b.api, url, b.target)
            }
        }
    }
    private fun showFailure(api: BbcApi, url: String, target: ImageView) {
        target.setImageBitmap(failureBitmap())
        target.setTag(R.id.beeb_image_request, Failure(api, url))
        failedViews.add(target)
    }
    private fun clearFailure(target: ImageView) {
        if (target.getTag(R.id.beeb_image_request) is Failure) target.setTag(R.id.beeb_image_request, null)
        failedViews.remove(target)
    }

    fun clear(context: Context? = null) {
        memory()?.evictAll(); failed.clear()
        context?.let { ctx -> executor.execute { runCatching { File(ctx.cacheDir, DISK_NAME).deleteRecursively() } } }
    }
    /**
     * Forgets every failure, for example once the network is back, and reloads the views showing the failure tile
     * (as lazily as any other load). Main thread only.
     */
    fun retryFailed() {
        failed.clear()
        val views = failedViews.toList(); failedViews.clear()
        views.forEach { view ->
            val failure = view.getTag(R.id.beeb_image_request) as? Failure ?: return@forEach
            if (view.tag == failure.url) load(failure.api, failure.url, view)
        }
    }
    fun retry(api: BbcApi, url: String, target: ImageView) {
        val showing = (target.getTag(R.id.beeb_image_request) as? Failure)?.url == url
        if (url.isNotEmpty() && (failed.remove(url) || showing)) load(api, url, target)
    }
    fun reload(api: BbcApi, url: String, target: ImageView) { failed.remove(url); load(api, url, target) }
    fun load(api: BbcApi, url: String, target: ImageView) {
        (target.getTag(R.id.beeb_image_request) as? Binding)?.let { previous ->
            if (previous.url == url && !previous.done && target.tag == url) return // already pending for this URL
            previous.dispose()
        }
        clearFailure(target)
        target.tag = url
        if (url.isEmpty()) { target.setImageBitmap(placeholderTile()); return }
        memory(target.context)?.get(url)?.let { target.setImageBitmap(it); return }
        if (failed.contains(url)) { showFailure(api, url, target); return }
        target.setImageBitmap(placeholderTile())
        val binding = Binding(api, url, target)
        target.setTag(R.id.beeb_image_request, binding)
        binding.start()
    }
}
