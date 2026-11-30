package dev.enginehost

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CopyOnWriteArrayList

/** The bytes a game takes, found by walking it once; bounded so a pathological tree cannot hold the walk forever. */
object FolderSize {
    const val MAX_ENTRIES = 200_000

    fun measure(target: File, requireComplete: Boolean = false, cancelled: () -> Boolean = { false }): Long {
        if (!target.exists()) {
            if (requireComplete) throw IOException("Path is unavailable: $target")
            return 0L
        }
        if (target.isFile) return target.length()
        var total = 0L
        var entries = 0
        var incomplete = false
        val walk = runCatching {
            Files.walkFileTree(
                target.toPath(),
                object : SimpleFileVisitor<Path>() {
                    private fun canVisit(): Boolean {
                        if (!cancelled() && ++entries <= MAX_ENTRIES) return true
                        incomplete = true
                        return false
                    }

                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                        if (canVisit()) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!canVisit()) return FileVisitResult.TERMINATE
                        total += attrs.size()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        incomplete = true
                        return if (canVisit()) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE
                    }
                },
            )
        }
        if (requireComplete && (incomplete || walk.isFailure)) {
            throw IOException("Could not measure all entries under $target", walk.exceptionOrNull())
        }
        return total
    }
}

/**
 * The scan, held by the process rather than by a screen: leaving the scan
 * screen (or turning the device) does not stop it, the screen reattaches
 * to whatever is running, and a stopped or killed scan resumes cheaply
 * because [GameLibraryStore] keeps what it learned. Two phases on one
 * background thread: the walk, then sizes for the games it found (a size
 * needs a walk of the whole game, which is why it comes after the list is
 * usable, and why sorting by size fills in as it goes).
 */
object ScanController {
    enum class Phase { IDLE, SCANNING, MEASURING }

    data class State(
        val phase: Phase = Phase.IDLE,
        val root: String? = null,
        val directoriesExamined: Int = 0,
        val found: Int = 0,
        val measured: Int = 0,
        /** Set when a walk ends; null while one is running or none has run. */
        val summary: GameScanner.Summary? = null,
        val scanFailed: Boolean = false,
        val measurementStopped: Boolean = false,
        val measurementFailed: Boolean = false,
        val stopping: Boolean = false,
        val rootUnavailable: Boolean = false,
        val scanId: Long = 0,
    )

    fun interface Observer {
        fun onScanState(state: State)
    }

    private val main = Handler(Looper.getMainLooper())
    private val observers = CopyOnWriteArrayList<Observer>()
    private var scanner: GameScanner? = null
    private var scanId = 0L

    @Volatile
    private var stopRequested = false

    @Volatile
    var state: State = State()
        private set

    fun observe(observer: Observer) {
        observers += observer
        observer.onScanState(state)
    }

    fun unobserve(observer: Observer) {
        observers -= observer
    }

    val running: Boolean get() = state.phase != Phase.IDLE

    @Synchronized
    private fun publish(next: State) {
        val snapshot = next.copy(stopping = next.phase != Phase.IDLE && stopRequested, scanId = scanId)
        state = snapshot
        main.post {
            // A returning screen may have already observed a newer snapshot.
            if (state === snapshot) observers.forEach { it.onScanState(snapshot) }
        }
    }

    /** Starts walking [root]; [full] ignores everything already learned. A scan already running is left alone. */
    @Synchronized
    fun start(context: Context, root: File, full: Boolean = false): Boolean {
        if (running) return false
        scanId++
        stopRequested = false
        val app = context.applicationContext
        val rootPath = root.path
        publish(State(Phase.SCANNING, rootPath))
        Thread {
            val rootAvailable = try {
                root.isDirectory
            } catch (denied: SecurityException) {
                android.util.Log.w("enginehost-scan", "Cannot access the scan folder", denied)
                false
            }
            if (!rootAvailable) {
                publish(State(Phase.IDLE, rootPath, rootUnavailable = true))
                return@Thread
            }
            val scan = runCatching {
                val library = GameLibraryStore(app)
                val active = GameScanner(EngineRegistryStore.rows(app), store = library)
                synchronized(this) { scanner = active }
                if (stopRequested) active.cancel()
                active.scan(
                    root,
                    object : GameScanner.Listener {
                        override fun onProgress(directoriesExamined: Int, found: Int) {
                            publish(State(Phase.SCANNING, rootPath, directoriesExamined, found))
                        }

                        override fun onFound(finding: GameFinding) = Unit

                        override fun onFinished(summary: GameScanner.Summary) {
                            publish(State(Phase.SCANNING, rootPath, summary.directoriesExamined, summary.found, summary = summary))
                        }
                    },
                    full,
                )
                library
            }
            scan.exceptionOrNull()?.let { android.util.Log.w("enginehost-scan", "Folder scan failed", it) }
            val summary = state.summary
            // A scan that stopped or could not read its root has no fresh results to measure.
            val rootUnreadable = summary?.directoriesExamined == 1 && summary.unreadable > 0
            val measurementFailure = if (!stopRequested && !rootUnreadable) {
                scan.getOrNull()?.let { library ->
                    runCatching { measure(library, rootPath, summary) }.exceptionOrNull()
                }
            } else null
            measurementFailure?.let {
                android.util.Log.w("enginehost-scan", "Could not finish measuring folder sizes", it)
            }
            synchronized(this) {
                scanner = null
                val stoppedBeforeMeasurement = summary != null && !summary.stoppedEarly && !rootUnreadable
                publish(state.copy(
                    phase = Phase.IDLE,
                    scanFailed = scan.isFailure,
                    measurementStopped = stopRequested && (state.phase == Phase.MEASURING || stoppedBeforeMeasurement),
                    measurementFailed = measurementFailure != null,
                ))
            }
        }.apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
            name = "enginehost-scan-control"
        }.start()
        return true
    }

    /** Stops the walk or size pass. What was found or fully measured so far is kept. */
    @Synchronized
    fun stop(expectedScanId: Long) {
        if (!running || stopRequested || scanId != expectedScanId) return
        stopRequested = true
        publish(state)
        scanner?.cancel()
    }

    private fun measure(library: GameLibraryStore, root: String, summary: GameScanner.Summary?) {
        var measured = 0
        var lastPath: String? = null
        var incompleteMeasurements = false
        publish(State(Phase.MEASURING, root, summary?.directoriesExamined ?: 0, summary?.found ?: 0, 0, summary))
        measureFolders@ while (!stopRequested) {
            val batch = library.unmeasured(root, MEASURE_BATCH, afterPath = lastPath)
            if (batch.isEmpty()) break
            lastPath = batch.last()
            for (path in batch) {
                if (stopRequested) break@measureFolders
                val target = File(path)
                val size = try {
                    val bytes = FolderSize.measure(target, requireComplete = true) { stopRequested }
                    if (!target.exists()) throw IOException("Path is unavailable: $path")
                    bytes
                } catch (failure: Exception) {
                    if (failure !is IOException && failure !is SecurityException) throw failure
                    incompleteMeasurements = true
                    continue
                }
                if (stopRequested) break@measureFolders
                library.setSize(path, size)
                measured++
                if (measured % 5 == 0) publish(State(Phase.MEASURING, root, summary?.directoriesExamined ?: 0, summary?.found ?: 0, measured, summary))
            }
        }
        publish(State(Phase.MEASURING, root, summary?.directoriesExamined ?: 0, summary?.found ?: 0, measured, summary))
        if (incompleteMeasurements && !stopRequested) throw IOException("Some scan results could not be fully measured")
    }

    private const val MEASURE_BATCH = 100
}
