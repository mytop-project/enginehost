package dev.enginehost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * A game's picture, from local sources only (mytop-project/tracker#240): a picture the person
 * chose for it, else the game's own icon ([GameIcon]: the one its engine configures, or its
 * executable's). Never fetched, never made up: a game with neither is drawn as a plate of
 * its engine's colour with its initial, the same honest stand-in the game page uses.
 *
 * Every screen asks here: the game page, the launch screen, the loading cover, and the
 * library's rows and shelves, which draw through [bind]. A row's picture is resolved once,
 * off the main thread, and kept as a small thumbnail in the app's cache keyed by the game's
 * path and the folder's and the chosen picture's modification times, with the newest in
 * memory; scrolling a long library reads nothing on the main thread.
 */
object GameArt {
    /** The thumbnail edge on rows and shelves, in pixels; big enough for a 72 dp slot at 3x density. */
    private const val THUMB_PX = 216

    /** Largest edge a chosen picture is kept at. */
    private const val CHOSEN_PX = 1024

    private val memory = object : LruCache<String, Bitmap>(8 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** Games with no picture, so a row does not look again on every bind. */
    private val none = LruCache<String, Boolean>(4096)
    private val cacheLock = Any()
    private var artRevision = 0L

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "enginehost-art").apply { isDaemon = true } }

    /** The full-size picture, for the game page and the launch screen. Reads files: not for the main thread. */
    fun load(context: Context, gameFolder: File, engine: String?, engineContext: String?, execFile: String?): Bitmap? =
        chosenFile(context, gameFolder).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) }
            ?: GameIcon.load(gameFolder, engine, engineContext, execFile)

    fun load(context: Context, gameFolder: File, config: EngineConfig): Bitmap? =
        load(context, gameFolder, config.engine, config.engineContext, config.execFile)

    /**
     * Draws [row]'s picture into [view]: at once from memory, else its plate now and the
     * picture when the worker has it, if the view still shows that game by then.
     */
    fun bind(view: ImageView, row: GameRow) {
        view.tag = row.path
        val key = row.path
        memory.get(key)?.let {
            view.setImageBitmap(it)
            return
        }
        view.setImageDrawable(plate(view.context, row.name, row.engine))
        // A scan's archive or loose file has no folder to look in.
        if (row.kind != FindingKind.FOLDER || none.get(key) == true) return
        val context = view.context.applicationContext
        worker.execute {
            // A fast scroll queues a job per row passed; a view that shows another game by the time
            // its job runs needs nothing read for this one (mytop-project/tracker#768).
            if (view.tag != key) return@execute
            val revision = synchronized(cacheLock) { artRevision }
            val thumb = runCatching { thumbnail(context, row) }.getOrNull()
            synchronized(cacheLock) {
                if (revision != artRevision) return@execute
                if (thumb == null) none.put(key, true) else memory.put(key, thumb)
            }
            if (thumb != null) view.post {
                if (view.tag == key && synchronized(cacheLock) { revision == artRevision }) {
                    view.setImageBitmap(thumb)
                }
            }
        }
    }

    /** Keeps [uri]'s picture as [gameFolder]'s, scaled down; reads and writes files, so off the main thread. */
    fun choose(context: Context, gameFolder: File, uri: Uri) {
        val bitmap = decodeScaled(CHOSEN_PX) { options ->
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } ?: throw IllegalArgumentException("That file is not a picture")
        val target = chosenFile(context, gameFolder)
        val directory = requireNotNull(target.parentFile)
        directory.mkdirs()
        val partial = File.createTempFile("art-", ".partial", directory)
        try {
            val written = partial.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!written || !partial.renameTo(target)) throw java.io.IOException("Could not keep the picture")
        } finally {
            partial.delete()
        }
        forget(gameFolder)
    }

    /** Drops [gameFolder]'s chosen picture; its own icon is used again. */
    fun clearChosen(context: Context, gameFolder: File) {
        val chosen = chosenFile(context, gameFolder)
        if (!chosen.delete() && chosen.exists()) throw java.io.IOException("Could not remove the chosen picture")
        forget(gameFolder)
    }

    fun hasChosen(context: Context, gameFolder: File): Boolean = chosenFile(context, gameFolder).isFile

    private fun forget(gameFolder: File) {
        synchronized(cacheLock) {
            artRevision++
            memory.remove(gameFolder.path)
            none.remove(gameFolder.path)
        }
    }

    private fun thumbnail(context: Context, row: GameRow): Bitmap? {
        val folder = File(row.path)
        val chosen = chosenFile(context, folder)
        val stamp = "${folder.lastModified()}-${if (chosen.isFile) chosen.lastModified() else 0}"
        val directory = File(context.cacheDir, "game-art")
        val cached = File(directory, "${key(folder)}-$stamp.png")
        if (cached.isFile) BitmapFactory.decodeFile(cached.path)?.let { return it }
        val full = load(context, folder, row.engine, row.engineContext, row.launch) ?: return null
        val thumb = scale(full, THUMB_PX)
        directory.mkdirs()
        runCatching { cached.outputStream().use { thumb.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        // The name carries the folder's and the chosen picture's times, so each change wrote a new
        // file beside the old ones and nothing removed them (mytop-project/tracker#768). The game's
        // older thumbnails go once its new one is written.
        forgetThumbnails(directory, folder, keep = cached)
        return thumb
    }

    /** Deletes [folder]'s cached thumbnails in [directory], all but [keep]. */
    private fun forgetThumbnails(directory: File, folder: File, keep: File? = null) {
        val prefix = "${key(folder)}-"
        directory.listFiles { file -> file.name.startsWith(prefix) && file != keep }?.forEach { it.delete() }
    }

    /** Plates by engine and initial: a long list has few distinct ones. */
    private val plates = LruCache<String, Bitmap>(256)

    /** The plate a game without a picture wears: its engine's colour, its initial. */
    fun plate(context: Context, name: String, engine: String?): Drawable {
        val letter = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: ""
        val plateKey = "${engine.orEmpty()}|$letter|${context.resources.configuration.uiMode}|${Accent.generation}"
        plates.get(plateKey)?.let { return BitmapDrawable(context.resources, it) }
        val size = THUMB_PX
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = engine?.let { EngineHues.color(context, it) } ?: AccentViewInflater.colour(context, R.color.eh_surface_variant)
        }
        val radius = size * 0.12f
        canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, fill)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (AccentPalette.contrast(0xFF000000.toInt(), fill.color) >= 4.5) 0xFF06121C.toInt() else 0xFFFFFFFF.toInt()
            textSize = size * 0.5f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val y = size / 2f - (ink.descent() + ink.ascent()) / 2
        canvas.drawText(letter, size / 2f, y, ink)
        plates.put(plateKey, bitmap)
        return BitmapDrawable(context.resources, bitmap)
    }

    private fun chosenFile(context: Context, gameFolder: File): File =
        File(File(context.filesDir, "game-art"), "${key(gameFolder)}.png")

    private fun key(gameFolder: File): String {
        val path = runCatching { gameFolder.canonicalPath }.getOrDefault(gameFolder.absolutePath)
        return MessageDigest.getInstance("SHA-256").digest(path.toByteArray()).take(10).joinToString("") { "%02x".format(it) }
    }

    private fun decodeScaled(bytes: ByteArray, edge: Int): Bitmap? =
        decodeScaled(edge) { options -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }

    private fun decodeScaled(edge: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
        val decoded = decode(BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        return scale(decoded, edge)
    }

    private fun scale(bitmap: Bitmap, edge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= edge) return bitmap
        val ratio = edge.toFloat() / longest
        return Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1), (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
    }
}
