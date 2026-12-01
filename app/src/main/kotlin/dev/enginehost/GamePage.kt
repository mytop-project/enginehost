package dev.enginehost

import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.File

/**
 * One game's page: its name, engine and state, the cover plate, Play, then Run
 * with, Controls and Saves, then Game setup and Manage (its favourite, a problem
 * report, taking it off the list). It draws
 * into whatever view tree it is given, so the same page is the
 * [GameActivity] on a narrow window and a pane beside Home's list on a wide
 * one (mytop-project/tracker#234); there is one page, not two.
 *
 * Game setup lives here and nowhere on Home (UI assessment 2026-09-24, H9):
 * it is always about one game, so it is reached from that game.
 */
class GamePage(
    private val activity: EnginehostActivity,
    private val root: View,
    /** Called after the game was taken off the list. */
    private val onRemoved: () -> Unit,
    private val onLibraryChanged: () -> Unit = {},
) {
    private var folder: File? = null

    /** What the primary button does; Play until the state has been read. */
    private var primary = GamePrimary.PLAY
    private var favourite: Boolean? = null
    private val favouriteWrites = mutableSetOf<File>()

    /** Whether the person chose this game's picture, read with the rest of its state. */
    private var chosenPicture = false
    private var folderLineExpanded = false

    val playButton: Button get() = root.findViewById(R.id.playButton)

    init {
        playButton.setOnClickListener {
            // Play, Get the core and Approve the core are all the launch: its plan sends the person
            // to the catalog or the trust screen when that is the next step.
            if (primary == GamePrimary.SET_UP) openSetup() else play()
        }
        root.findViewById<Button>(R.id.setupButton).setOnClickListener { openSetup() }
        root.findViewById<Button>(R.id.manageButton).setOnClickListener { showManage() }
        root.findViewById<TextView>(R.id.gamePath).apply {
            isClickable = true
            isFocusable = true
            background = AccentViewInflater.drawable(context, R.drawable.eh_row_bg)
            setOnClickListener {
                folderLineExpanded = !folderLineExpanded
                showFolderLine()
            }
        }
    }

    /** Shows [game]'s page. */
    fun show(game: File) {
        if (folder != game) {
            folderLineExpanded = false
            primary = GamePrimary.PLAY
            favourite = null
            chosenPicture = false
            playButton.setText(primary.label)
            playButton.isEnabled = false
            root.findViewById<View>(R.id.retryGameDetails).visibility = View.GONE
            showTestingRow(game, null)
            root.findViewById<android.view.ViewGroup>(R.id.gameSections).removeAllViews()
            root.findViewById<View>(R.id.gameEngine).visibility = View.GONE
            root.findViewById<View>(R.id.plateLine).visibility = View.GONE
            root.findViewById<ImageView>(R.id.plateArt).apply {
                setImageDrawable(null)
                visibility = View.GONE
            }
            root.findViewById<View>(R.id.platePlaceholder).visibility = View.VISIBLE
            root.findViewById<TextView>(R.id.gameStatus).apply {
                setText(R.string.game_details_loading)
                setTextColor(ContextCompat.getColor(activity, R.color.eh_text_secondary))
                visibility = View.VISIBLE
            }
        }
        folder = game
        refresh()
    }

    /** Forgets the game, for when it was taken off the list. */
    fun clear() {
        folder = null
    }

    /** The game this page shows, or null before one was chosen. */
    val game: File? get() = folder

    /** Play may be disabled while the game loads or when the folder is unavailable. */
    fun focusTarget(): View =
        playButton.takeIf { it.isEnabled }
            ?: root.findViewById<View>(R.id.retryGameDetails).takeIf { it.isShown }
            ?: root.findViewById(R.id.setupButton)

    /**
     * The folder is named the way the person knows it; the full location (a raw
     * mount path on some devices) is one press away, not the first thing read
     * (mytop-project/tracker#36).
     */
    private fun showFolderLine() {
        val game = folder ?: return
        root.findViewById<TextView>(R.id.gamePath).text = if (folderLineExpanded) {
            game.absolutePath
        } else {
            activity.getString(R.string.game_folder_line, game.name.ifBlank { game.absolutePath })
        }
    }

    /**
     * Bumped per refresh. A refresh answers only while it is the newest, so
     * an older one (onResume racing a change on the page) cannot land last
     * and put back a stale Play state or favourite mark (review, 2026-10-16).
     */
    private var generation = 0

    /** Reads the game's state and its sections again, for when setup or a choice on this page may have changed them. */
    fun refresh() {
        val game = folder ?: return
        val current = ++generation
        val retry = root.findViewById<Button>(R.id.retryGameDetails)
        val statusView = root.findViewById<TextView>(R.id.gameStatus)
        if (retry.visibility == View.VISIBLE) {
            statusView.setText(R.string.game_details_loading)
            statusView.setTextColor(ContextCompat.getColor(activity, R.color.eh_text_secondary))
            retry.isClickable = false
        }
        showFolderLine()
        showTitle(game, null)
        Async.run {
            // The testing configuration is a file: read here, not on the main thread.
            val testing = runCatching { TestingConfigStore.of(activity).get(game) }.getOrNull()
            Async.onMain(activity) {
                if (current == generation && folder == game) showTestingRow(game, testing)
            }
            val isFavourite = runCatching { GameLibraryStore(activity.applicationContext).isFavourite(game) }.getOrNull()
            val hasChosenPicture = runCatching { GameArt.hasChosen(activity, game) }.getOrDefault(false)
            val status = try {
                GameStatus.of(activity, game)
            } catch (error: Exception) {
                Async.onMain(activity) {
                    if (folder != game || current != generation) return@onMain
                    val sections = root.findViewById<android.view.ViewGroup>(R.id.gameSections)
                    val restoreFocus = !retry.isInTouchMode && (playButton.hasFocus() || sections.hasFocus())
                    playButton.isEnabled = false
                    sections.removeAllViews()
                    retry.visibility = View.VISIBLE
                    retry.setOnClickListener { if (retry.isClickable) refresh() }
                    retry.isClickable = true
                    if (restoreFocus) retry.requestFocus()
                    statusView.apply {
                        text = ErrorText.of(activity, error, R.string.game_details_failed)
                        visibility = View.VISIBLE
                        setTextColor(ContextCompat.getColor(activity, R.color.eh_caution))
                    }
                }
                return@run
            }
            // The art is the game's own icon (GameIcon), read from the same
            // config the status just resolved. The executable can sit on
            // removable storage, so this stays off the thread that is drawing.
            val art = status.config?.let { config -> runCatching { GameArt.load(activity, game, config) }.getOrNull() }
            Async.onMain(activity) {
                if (folder != game || current != generation) return@onMain
                showTitle(game, status.title)
                favourite = isFavourite
                chosenPicture = hasChosenPicture
                primary = status.primary
                playButton.apply {
                    setText(status.primary.label)
                    isEnabled = status.primary.enabled
                }
                val retryHadFocus = retry.hasFocus()
                retry.visibility = View.GONE
                if (retryHadFocus) focusTarget().requestFocus()
                statusView.apply {
                    text = status.text
                    // "Ready" said nothing Play does not (mytop-project/tracker#620, E10): the line shows only what stands in the way.
                    visibility = if (status.ok) View.GONE else View.VISIBLE
                    setTextColor(
                        ContextCompat.getColor(activity, if (status.ok) R.color.eh_text_secondary else R.color.eh_caution),
                    )
                }
                root.findViewById<TextView>(R.id.gameEngine).apply {
                    if (status.engine == null) {
                        visibility = View.GONE
                    } else {
                        text = status.chip
                        EngineHues.paintChip(this, status.engine)
                        visibility = View.VISIBLE
                    }
                }
                showPlate(art, status)
                loadSections(game, status, current)
            }
        }
    }

    /** The sections read the plugin catalogs and the save folder, so they come a moment after the page, off the main thread. */
    private fun loadSections(game: File, status: GameStatus, current: Int) {
        Async.load(activity, work = {
            GameSectionsLoader.load(activity.applicationContext, game, status)
        }, failed = {
            if (folder == game && current == generation) {
                val container = root.findViewById<android.widget.LinearLayout>(R.id.gameSections)
                val restoreFocus = container.hasFocus() && !container.isInTouchMode
                container.removeAllViews()
                val retry = activity.layoutInflater.inflate(R.layout.item_primary_button, container, false) as Button
                retry.setText(R.string.game_sections_retry)
                retry.setOnClickListener {
                    if (!retry.isClickable) return@setOnClickListener
                    retry.isClickable = false
                    retry.setText(R.string.game_sections_loading)
                    loadSections(game, status, current)
                }
                container.addView(retry)
                if (restoreFocus) retry.requestFocus()
            }
        }) { sections ->
            if (folder != game || current != generation) return@load
            val container = root.findViewById<android.widget.LinearLayout>(R.id.gameSections)
            val restoreFocus = container.hasFocus() && !container.isInTouchMode
            GameSectionsView(activity, container, game) { refresh() }.show(sections)
            if (restoreFocus && !container.hasFocus()) focusTarget().requestFocus()
        }
    }

    /** A pending testing configuration from Game setup, with Keep and Discard one press away. */
    private fun showTestingRow(game: File, pending: TestingConfigStore.Pending?) {
        TestingConfigRow.show(activity, playButton, game, pending) { refresh() }
    }

    private fun showTitle(game: File, configTitle: String?) {
        val title = configTitle ?: game.name.ifBlank { game.absolutePath }
        root.findViewById<TextView>(R.id.gameTitle).text = title
        root.findViewById<TextView>(R.id.plateTitle).text = title
    }

    /**
     * The cover plate that fills this screen's freed space, so the window
     * holds the thing and not flat background: the game's own art when it
     * has any, and when it does not, the same plate with the same two
     * lines -- its name and what it is -- rather than a stand-in cover
     * (design language, 2026-09-17: a made-up cover is a lie about the
     * thing). The name is the plate's title line, already shown; while
     * resolution has not answered, the plate shows that name alone.
     */
    private fun showPlate(art: Bitmap?, status: GameStatus) {
        root.findViewById<ImageView>(R.id.plateArt).apply {
            if (art != null) setImageBitmap(art)
            visibility = if (art == null) View.GONE else View.VISIBLE
        }
        root.findViewById<TextView>(R.id.plateLine).apply {
            text = status.chip.ifBlank { status.text }
            visibility = View.VISIBLE
        }
        root.findViewById<View>(R.id.platePlaceholder).visibility = if (art == null) View.VISIBLE else View.GONE
    }

    /** Marks or unmarks this game as a favourite; the database is written off the main thread. */
    private fun setFavourite(game: File, mark: Boolean) {
        if (!favouriteWrites.add(game)) return
        val library = GameLibraryStore(activity.applicationContext)
        Async.load(activity, work = { library.setFavourite(game, mark) }, failed = { error ->
            favouriteWrites.remove(game)
            if (folder == game) {
                Toast.makeText(activity, ErrorText.of(activity, error, R.string.favourite_write_failed), Toast.LENGTH_LONG).show()
            }
        }) {
            favouriteWrites.remove(game)
            onLibraryChanged()
            if (folder == game) {
                favourite = mark
                refresh()
            }
        }
    }

    /**
     * Manage: what is done to the game rather than with it, in one sheet below Game setup
     * (mytop-project/tracker#644): its favourite mark, a problem report, and taking it off the list.
     */
    private fun showManage() {
        val game = folder ?: return
        val title = root.findViewById<TextView>(R.id.gameTitle).text.toString().ifBlank { game.name }
        Sheet(activity)
            .title(R.string.action_manage)
            .apply {
                when (favourite) {
                    true -> choice(R.string.action_remove_favourite) { setFavourite(game, false) }
                    false -> choice(R.string.action_add_favourite) { setFavourite(game, true) }
                    null -> choice(R.string.favourite_read_retry) { if (folder == game) refresh() }
                }
            }
            .choice(R.string.playlist_add_game) { addToPlaylist(game) }
            .choice(R.string.action_choose_picture) { choosePicture(game) }
            .apply {
                if (chosenPicture) choice(R.string.action_own_picture) { ownPicture(game) }
            }
            .choice(R.string.action_report) { activity.startActivity(ProblemReportActivity.intent(activity, game)) }
            .choice(R.string.action_remove, Sheet.Tone.DANGER) { confirmRemove(game, title) }
            .show()
    }

    private fun addToPlaylist(game: File) {
        val library = GameLibraryStore(activity.applicationContext)
        val failed: (Throwable) -> Unit = {
            Toast.makeText(activity, R.string.playlist_operation_failed, Toast.LENGTH_SHORT).show()
        }
        Async.load(activity, work = library::playlists, failed = failed) { playlists ->
            val sheet = Sheet(activity).title(R.string.playlist_add_game)
            if (playlists.isEmpty()) {
                sheet.message(R.string.playlist_create_first).choice(android.R.string.ok) {}
            }
            playlists.forEach { playlist ->
                sheet.choice(playlist.name) {
                    Async.load(activity, work = { library.addPlaylistGame(playlist.id, game) }, failed = failed) {
                        onLibraryChanged()
                        Toast.makeText(activity, R.string.playlist_game_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            sheet.show()
        }
    }

    /** A picture of the person's own for this game (mytop-project/tracker#240), from the device's picker. */
    private fun choosePicture(game: File) {
        val key = "game-art-${System.nanoTime()}"
        var launcher: androidx.activity.result.ActivityResultLauncher<Intent>? = null
        launcher = activity.activityResultRegistry.register(
            key,
            androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            launcher?.unregister()
            val uri = result.data?.data ?: return@register
            Async.load(activity, work = {
                runCatching { GameArt.choose(activity.applicationContext, game, uri) }.exceptionOrNull()
            }) { failure ->
                if (failure != null) {
                    Toast.makeText(activity, ErrorText.of(activity, failure, R.string.picture_unusable), Toast.LENGTH_LONG).show()
                } else {
                    onLibraryChanged()
                }
                refresh()
            }
        }
        launcher.launch(StorageFolder.filePickerIntent(listOf("image/*")))
    }

    private fun ownPicture(game: File) {
        Async.load(activity, work = { GameArt.clearChosen(activity.applicationContext, game) }, failed = {
            Toast.makeText(activity, R.string.picture_remove_failed, Toast.LENGTH_LONG).show()
        }) {
            onLibraryChanged()
            refresh()
        }
    }

    private fun openSetup() {
        val game = folder ?: return
        activity.startActivity(
            Intent(activity, ConfigEditorActivity::class.java)
                .putExtra(ConfigEditorActivity.EXTRA_PATH, game.absolutePath),
        )
    }

    private fun play() {
        val game = folder ?: return
        if (!game.isDirectory) {
            Toast.makeText(activity, R.string.game_folder_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        GameRunner.run(activity, game)
    }

    private fun confirmRemove(game: File, title: String) {
        Sheet(activity)
            .title(R.string.remove_game_title)
            .message(activity.getString(R.string.remove_game_message, title))
            .choice(R.string.remove, Sheet.Tone.DANGER) {
                val library = GameLibraryStore(activity.applicationContext)
                Async.load(activity, work = { library.forget(game) }, failed = { error ->
                    Toast.makeText(activity, ErrorText.of(activity, error, R.string.library_remove_failed), Toast.LENGTH_LONG).show()
                }) {
                    if (folder == game) onRemoved() else onLibraryChanged()
                }
            }
            .show()
    }
}
