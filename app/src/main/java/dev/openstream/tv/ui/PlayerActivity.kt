package dev.openstream.tv.ui

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.ui.PlayerView
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.TimeBar
import androidx.media3.ui.AspectRatioFrameLayout
import dev.openstream.tv.R
import dev.openstream.tv.BuildConfig
import dev.openstream.tv.data.AppRepository
import dev.openstream.tv.data.Channel
import dev.openstream.tv.data.ChannelStabilityStore
import dev.openstream.tv.data.DecoderPreference
import dev.openstream.tv.data.HomeChannelRanker
import dev.openstream.tv.data.Preferences
import dev.openstream.tv.data.ResizeMode
import dev.openstream.tv.data.VodHistory
import dev.openstream.tv.local.LocalControlServer
import dev.openstream.tv.player.PlaybackDiagnostics
import dev.openstream.tv.player.PlayerFactory
import dev.openstream.tv.player.RecoveryDelayPolicy
import dev.openstream.tv.player.VodAudioPolicy
import dev.openstream.tv.player.VodSeekPosition
import java.util.Locale

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class PlayerActivity : ComponentActivity() {
    private lateinit var playerView: PlayerView
    private lateinit var banner: LinearLayout
    private lateinit var title: TextView
    private lateinit var hint: TextView
    private lateinit var diagnosticsView: TextView
    private lateinit var guideOverlay: LinearLayout
    private lateinit var guideList: RecyclerView
    private lateinit var guideAdapter: ChannelAdapter
    private lateinit var guideFilterButton: Button
    private lateinit var guideEmpty: TextView
    private lateinit var preferences: Preferences
    private lateinit var stabilityStore: ChannelStabilityStore
    private lateinit var repository: AppRepository
    private var playbackSourceId: String? = null
    private var touchControls: LinearLayout? = null
    private var playPause: Button? = null
    private var vodTimeBar: DefaultTimeBar? = null
    private var vodElapsed: TextView? = null
    private var vodTotal: TextView? = null
    private var vodSeekHint: TextView? = null
    private var vodScrubPlayer: Player? = null
    private var vodControlsIntroduced = false
    private val dismissIntroControls = Runnable { hideTvControls() }
    private val vodHistory by lazy { VodHistory(this) }
    private var vodPositionMs = 0L
    private var vodLastSavedMs = 0L
    private var vodDurationMs = C.TIME_UNSET
    private var vodStarted = false
    private var vodCompleted = false
    private var resumeDialog: AlertDialog? = null
    private var vodErrorDialog: AlertDialog? = null
    private var vodPreferPcm = !BuildConfig.IS_MOBILE
    private var vodAudioRecoveryAttempted = false
    private val subtitleId get() = intent.getStringExtra(EXTRA_VOD_SUBTITLE_ID) ?: channels.getOrNull(index)?.id
    private var playlistReceiverRegistered = false
    private var player: ExoPlayer? = null
    private var channels = emptyList<Channel>()
    private var index = 0
    private var retryAttempt = 0
    private val retryHandler = Handler(Looper.getMainLooper())
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private var wasOffline = false
    private var bufferingSinceMs = 0L
    private var lastPlaybackPositionMs = C.TIME_UNSET
    private var stagnantChecks = 0
    private var hasBeenReady = false
    private var diagnosticsVisible = false
    private var networkState = "conectada"
    private var currentDecoderOverride: DecoderPreference? = null
    private var currentAudioDecoderOverride: DecoderPreference? = null
    private var currentQualityLimit = 0
    private val diagnostics = PlaybackDiagnostics()
    private var stableRunnable: Runnable? = null
    private var recoveryRunnable: Runnable? = null
    private var channelGeneration = 0
    private var guideFavoritesOnly = false
    private var bannerHideRunnable: Runnable? = null
    private var numberCommitRunnable: Runnable? = null
    private var numberBuffer = ""
    private val fallbackChannelIds = ArrayDeque<String>()

    private val vodProgressTick = object : Runnable {
        override fun run() {
            if (player == null || touchControls?.visibility != View.VISIBLE) return
            refreshVodTimeBar()
            retryHandler.postDelayed(this, VOD_PROGRESS_REFRESH_MS)
        }
    }

    private val playlistReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == LocalControlServer.ACTION_PLAYLISTS_CHANGED && !isPlaybackSourceAvailable()) finish()
        }
    }

    private fun isPlaybackSourceAvailable(): Boolean =
        playbackSourceId?.let { id ->
            id !in repository.hiddenPlaylistSourceIds() && repository.listPlaylistSources().any { it.id == id }
        } == true

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            retryHandler.post {
                if (!isNetworkAvailable()) {
                    player?.let(::captureVodPosition)
                    wasOffline = true
                    networkState = "sin conexión"
                    hint.text = "Sin conexión · esperando a que vuelva la red…"
                    showBanner()
                }
            }
        }

        override fun onAvailable(network: Network) {
            retryHandler.post {
                if (wasOffline) {
                    wasOffline = false
                    networkState = "conectada"
                    cancelRecovery()
                    if (vodErrorDialog == null && (!isVod || !vodCompleted)) {
                        restartStream("Red recuperada · reconectando…")
                    }
                }
            }
        }
    }

    private val healthWatchdog = object : Runnable {
        override fun run() {
            val current = player
            if (current != null) {
                val now = SystemClock.elapsedRealtime()
                val bufferingLimit = if (!hasBeenReady && fallbackChannelIds.isNotEmpty()) INITIAL_FALLBACK_BUFFERING_MS else MAX_BUFFERING_MS
                if (current.playbackState == Player.STATE_BUFFERING && bufferingSinceMs > 0 && now - bufferingSinceMs >= bufferingLimit) {
                    if (!tryNextFallback("Canal sin señal · probando alternativa…")) {
                        scheduleRecovery("El flujo tarda demasiado · reiniciando…", immediate = true)
                    }
                } else if (!isVod && current.playbackState == Player.STATE_ENDED && recoveryRunnable == null) {
                    if (!tryNextFallback("El directo terminó · probando alternativa…")) {
                        scheduleRecovery("El directo terminó · intentando volver…")
                    }
                } else if (current.isPlaying) {
                    val position = current.currentPosition
                    if (isVod) {
                        captureVodPosition(current)
                        if (kotlin.math.abs(vodPositionMs - vodLastSavedMs) >= 30_000) persistVodProgress()
                    }
                    stagnantChecks = if (lastPlaybackPositionMs != C.TIME_UNSET && position - lastPlaybackPositionMs < MIN_PROGRESS_MS) stagnantChecks + 1 else 0
                    lastPlaybackPositionMs = position
                    if (stagnantChecks >= MAX_STAGNANT_CHECKS) {
                        scheduleRecovery("Reproducción bloqueada · recuperando…", immediate = true)
                    }
                } else {
                    stagnantChecks = 0
                    lastPlaybackPositionMs = current.currentPosition
                }
                updateDiagnostics()
            }
            retryHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!BuildConfig.IS_MOBILE) useTvFullscreen()
        preferences = Preferences(this)
        stabilityStore = ChannelStabilityStore(this)
        repository = AppRepository(this)
        val savedSource = repository.activePlaylistSource()
        playbackSourceId = intent.getStringExtra(EXTRA_SOURCE_ID) ?: savedSource?.id
        vodPositionMs = savedInstanceState?.getLong(EXTRA_VOD_POSITION) ?: 0L
        vodPreferPcm = savedInstanceState?.getBoolean(VOD_PREFER_PCM, !BuildConfig.IS_MOBILE) ?: !BuildConfig.IS_MOBILE
        vodAudioRecoveryAttempted = savedInstanceState?.getBoolean(VOD_AUDIO_RECOVERED) ?: false
        vodStarted = savedInstanceState?.getBoolean("vod_started") ?: false
        val vodUrl = intent.getStringExtra(EXTRA_VOD_URL)
        val channelId = savedInstanceState?.getString(EXTRA_CHANNEL_ID) ?: intent.getStringExtra(EXTRA_CHANNEL_ID)
        val selectedUrl = intent.getStringExtra(EXTRA_LIVE_URL)
        val cachedChannels = if (vodUrl == null && savedSource?.id == playbackSourceId)
            preferences.visibleChannels(savedSource?.let(repository::loadSavedPlaylist)) else emptyList()
        val savedChannels = if (selectedUrl != null && channelId != null &&
            channelId == intent.getStringExtra(EXTRA_CHANNEL_ID) && cachedChannels.none { it.url == selectedUrl }) {
            listOf(Channel(channelId, intent.getStringExtra(EXTRA_LIVE_TITLE).orEmpty(), selectedUrl)) +
                cachedChannels.filterNot { it.id == channelId }
        } else cachedChannels
        channels = if (vodUrl != null) listOf(Channel(
            id = requireNotNull(channelId),
            name = intent.getStringExtra(EXTRA_VOD_TITLE).orEmpty(),
            url = vodUrl,
            kind = dev.openstream.tv.data.ContentKind.MOVIE,
        )) else HomeChannelRanker.rank(
            channels = savedChannels,
            pinnedIds = preferences.pinnedChannelOrder,
            favoriteIds = emptySet(),
            watchCounts = emptyMap(),
            limit = savedChannels.size.coerceAtLeast(1),
            smart = false,
        )
        intent.getStringArrayListExtra(EXTRA_FALLBACK_CHANNEL_IDS)
            .orEmpty()
            .filterNot { it == channelId }
            .forEach(fallbackChannelIds::addLast)
        val selectedIndex = if (selectedUrl != null && channelId == intent.getStringExtra(EXTRA_CHANNEL_ID))
            channels.indexOfFirst { it.url == selectedUrl } else -1
        index = selectedIndex.takeIf { it >= 0 } ?: channels.indexOfFirst { it.id == channelId }.coerceAtLeast(0)
        buildUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    guideOverlay.visibility == View.VISIBLE -> hideGuide()
                    !BuildConfig.IS_MOBILE && touchControls?.visibility == View.VISIBLE -> hideTvControls()
                    else -> finish()
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        player?.let(::captureVodPosition)
        outState.putLong(EXTRA_VOD_POSITION, vodPositionMs)
        outState.putBoolean(VOD_PREFER_PCM, vodPreferPcm)
        outState.putBoolean(VOD_AUDIO_RECOVERED, vodAudioRecoveryAttempted)
        outState.putBoolean("vod_started", vodStarted)
        outState.putString(EXTRA_CHANNEL_ID, channels.getOrNull(index)?.id)
        super.onSaveInstanceState(outState)
    }

    private val isVod get() = intent.hasExtra(EXTRA_VOD_URL)

    private fun buildUi() {
        val mobile = BuildConfig.IS_MOBILE
        val root = FrameLayout(this).apply {
            setBackgroundColor(getColor(android.R.color.black))
            if (mobile) applyTouchInsets()
        }
        playerView = PlayerView(this).apply {
            useController = false
            isFocusable = true
            resizeMode = when (preferences.resizeMode) {
                ResizeMode.AJUSTAR -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                ResizeMode.RELLENAR -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                ResizeMode.ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                ResizeMode.ORIGINAL -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            }
        }
        root.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(12))
            setBackgroundColor(0xD9081724.toInt())
            background = getDrawable(R.drawable.hero_card)
        }
        title = label("", if (mobile) 20f else 27f).apply { maxLines = 2 }
        hint = label(if (mobile) "" else "OK: canales    ↑↓: cambiar    Atrás: salir", if (mobile) 14f else 16f, secondary = true)
        banner.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
        banner.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)))
        root.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96), Gravity.TOP).apply {
            setMargins(dp(26), dp(22), dp(26), 0)
        })
        diagnosticsView = label("", 13f).apply {
            visibility = View.GONE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(0xDD081019.toInt())
        }
        root.addView(
            diagnosticsView,
            FrameLayout.LayoutParams(if (mobile) ViewGroup.LayoutParams.MATCH_PARENT else dp(570), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.BOTTOM).apply {
                setMargins(dp(18), dp(18), dp(18), dp(if (mobile) 72 else 18))
            },
        )
        guideOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.tv_background)
            setPadding(dp(20), dp(22), dp(20), dp(20))
            visibility = View.GONE
        }
        val guideHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        guideHeader.addView(label("Canales", 28f).apply { setTypeface(null, android.graphics.Typeface.BOLD) }, LinearLayout.LayoutParams(0, dp(56), 1f))
        guideHeader.addView(action("Cerrar").apply { setOnClickListener { hideGuide() } }, LinearLayout.LayoutParams(dp(110), dp(52)))
        guideOverlay.addView(guideHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)))
        guideFilterButton = action("☆  Todos los canales").apply {
            setOnClickListener {
                guideFavoritesOnly = !guideFavoritesOnly
                refreshGuide()
                guideList.post { guideList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
            }
        }
        guideOverlay.addView(guideFilterButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { bottomMargin = dp(12) })
        guideAdapter = ChannelAdapter(
            onClick = { channel ->
                val chosen = channels.indexOfFirst { it.id == channel.id }
                if (chosen >= 0) play(chosen)
                hideGuide()
            },
            onLongClick = { channel -> toggleGuideFavorite(channel) },
        )
        guideList = RecyclerView(this).apply {
            itemAnimator = null
            layoutManager = LinearLayoutManager(this@PlayerActivity)
            adapter = guideAdapter
        }
        guideOverlay.addView(guideList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        guideEmpty = label("Aún no hay favoritos. Mantén pulsado un canal para añadirlo.", 16f, secondary = true).apply { visibility = View.GONE }
        guideOverlay.addView(guideEmpty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)))
        if (!mobile) guideOverlay.addView(label("OK: ver canal    Mantén OK: favorito", 14f, secondary = true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))
        addPlaybackControls(root)
        val guideWidth = if (mobile && resources.configuration.screenWidthDp < 600) ViewGroup.LayoutParams.MATCH_PARENT else dp(530)
        root.addView(guideOverlay, FrameLayout.LayoutParams(guideWidth, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
        setContentView(root)
        playerView.requestFocus()
    }

    private fun addPlaybackControls(root: FrameLayout) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(6))
            setBackgroundColor(0xF0171717.toInt())
            isClickable = true
            isFocusable = false
        }
        if (isVod) addVodTimeBar(panel)
        val controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
        }
        panel.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        fun control(text: String, description: String, weight: Float = 1f, click: () -> Unit): Button =
            action(text).apply {
                id = View.generateViewId()
                vodTimeBar?.let { nextFocusUpId = it.id }
                contentDescription = description
                setPadding(0, 0, 0, 0)
                setOnClickListener { click() }
                controls.addView(this, LinearLayout.LayoutParams(0, dp(48), weight))
            }
        control("‹", "Volver") { finish() }
        if (isVod) control("−10 s", "Retroceder 10 segundos") {
            skipVod(-10_000L)
        }
        else control("−", "Canal anterior") { play(index - 1) }
        playPause = control("▶", "Reproducir") {
            togglePlayback()
        }
        if (isVod) control("+10 s", "Avanzar 10 segundos") {
            skipVod(10_000L)
        }
        else {
            control("+", "Canal siguiente") { play(index + 1) }
            control("Canales", "Abrir selector de canales", 1.6f) { showGuide() }
        }
        if (isVod) {
            control("Audio", "Cambiar idioma de audio") { showTracks(C.TRACK_TYPE_AUDIO) }
            control("Subtítulos", "Cambiar subtítulos", 1.35f) { showTracks(C.TRACK_TYPE_TEXT) }
        }
        control("ⓘ", "Diagnóstico de reproducción") { toggleDiagnostics() }
        if (!BuildConfig.IS_MOBILE) {
            control("Ajustes", "Ajustes del reproductor", 1.4f) {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            panel.visibility = View.GONE
        }
        playPause?.let { vodTimeBar?.nextFocusDownId = it.id }
        touchControls = panel
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        if (BuildConfig.IS_MOBILE) playerView.setOnClickListener {
            val show = panel.visibility != View.VISIBLE
            if (!show) stopVodProgressUpdates()
            panel.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                startVodProgressUpdates()
                showBanner(autoHide = true)
            }
        }
    }

    private fun addVodTimeBar(panel: LinearLayout) {
        val times = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), 0)
        }
        vodElapsed = label("0:00", 14f).also {
            times.addView(it, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        vodSeekHint = label(
            if (BuildConfig.IS_MOBILE) "Arrastra para ir a otro punto" else "← / →  Mover    OK  Ir al punto",
            13f,
            secondary = true,
        ).apply {
            gravity = Gravity.CENTER
            maxLines = 1
        }.also { times.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        vodTotal = label("–:––", 14f).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }.also { times.addView(it, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)) }
        panel.addView(times, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        vodTimeBar = DefaultTimeBar(this).apply {
            id = View.generateViewId()
            contentDescription = "Posición de reproducción"
            isEnabled = false
            isFocusable = false
            setKeyTimeIncrement(10_000L)
            setPlayedColor(0xFF52CAFF.toInt())
            setScrubberColor(0xFFF0FAFF.toInt())
            setBufferedColor(0xFF567387.toInt())
            setUnplayedColor(0xFF394550.toInt())
            setOnFocusChangeListener { _, focused ->
                setBackgroundColor(if (focused) 0xFF204358.toInt() else android.graphics.Color.TRANSPARENT)
            }
            addListener(object : TimeBar.OnScrubListener {
                override fun onScrubStart(timeBar: TimeBar, position: Long) {
                    vodScrubPlayer = player
                    vodElapsed.showTimeBarText(vodTime(position))
                }

                override fun onScrubMove(timeBar: TimeBar, position: Long) {
                    vodElapsed.showTimeBarText(vodTime(position))
                }

                override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                    val current = vodScrubPlayer
                    vodScrubPlayer = null
                    if (!canceled && current != null && current === player) {
                        seekVodTo(current, position)
                    }
                }
            })
        }.also {
            panel.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
        }
    }

    private fun refreshVodTimeBar() {
        val bar = vodTimeBar ?: return
        val current = player
        val duration = current?.duration?.takeIf { it > 0L }
        val seekable = current != null && duration != null && canSeekVod(current)
        bar.setDuration(duration ?: C.TIME_UNSET)
        if (!seekable) {
            bar.isEnabled = false
            bar.isFocusable = false
        } else {
            bar.isFocusable = true
            bar.isEnabled = true
        }
        vodSeekHint.showTimeBarText(when {
            duration == null -> "Duración no disponible"
            !seekable -> "Esta fuente no permite avanzar ni retroceder"
            BuildConfig.IS_MOBILE -> "Arrastra para ir a otro punto"
            else -> "← / →  Mover    OK  Ir al punto"
        })
        vodTotal.showTimeBarText(duration?.let(::vodTime) ?: "–:––")
        val position = current?.currentPosition?.coerceIn(0L, duration ?: Long.MAX_VALUE) ?: 0L
        if (vodScrubPlayer == null) {
            bar.setPosition(position)
            vodElapsed.showTimeBarText(vodTime(position))
        }
        bar.setBufferedPosition(current?.bufferedPosition?.coerceIn(0L, duration ?: Long.MAX_VALUE) ?: 0L)
    }

    private fun TextView?.showTimeBarText(value: String) {
        if (this != null && !android.text.TextUtils.equals(text, value)) text = value
    }

    private fun startVodProgressUpdates() {
        if (vodTimeBar == null || player == null || touchControls?.visibility != View.VISIBLE) return
        retryHandler.removeCallbacks(vodProgressTick)
        vodProgressTick.run()
    }

    private fun stopVodProgressUpdates() {
        retryHandler.removeCallbacks(vodProgressTick)
        vodScrubPlayer = null
        vodTimeBar?.isEnabled = false
    }

    private fun canSeekVod(current: Player): Boolean =
        isVod && current.isCurrentMediaItemSeekable &&
            current.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)

    private fun skipVod(deltaMs: Long) {
        val current = player ?: return
        seekVodTo(current, current.currentPosition + deltaMs)
        if (touchControls?.visibility == View.VISIBLE) refreshVodTimeBar()
    }

    private fun seekVodTo(current: Player, positionMs: Long) {
        val target = VodSeekPosition.clamp(positionMs, current.duration, canSeekVod(current)) ?: return
        if (vodCompleted && target < current.duration) {
            vodCompleted = false
            vodLastSavedMs = 0L
        }
        vodPositionMs = target
        current.seekTo(target)
    }

    private fun showTracks(type: Int) {
        val current = player ?: return
        val subtitles = type == C.TRACK_TYPE_TEXT
        val trackGroups = current.currentTracks.groups.filter { it.type == type }
        val tracks = trackGroups
            .flatMap { group ->
                (0 until group.length).filter(group::isTrackSupported).map { group to it }
            }
        val dialog = AlertDialog.Builder(this).setTitle(if (subtitles) "Subtítulos" else "Idioma de audio")
            .setNegativeButton("Cerrar", null)
        if (!subtitles && isVod && !BuildConfig.IS_MOBILE) {
            dialog.setNeutralButton(if (vodPreferPcm) "Salida automática" else "PCM compatible") { _, _ ->
                if (player === current) {
                    vodAudioRecoveryAttempted = true
                    switchVodAudioOutput(!vodPreferPcm)
                }
            }
        }
        if (tracks.isEmpty()) {
            val message = when {
                subtitles -> "No hay pistas de subtítulos disponibles."
                current.playbackState != Player.STATE_READY -> "Esperando a que carguen las pistas de audio."
                trackGroups.isEmpty() -> "La fuente no ha proporcionado pistas de audio."
                else -> {
                    val codecs = trackGroups.flatMap { group ->
                        (0 until group.length).mapNotNull { group.getTrackFormat(it).sampleMimeType }
                    }.distinct().joinToString(", ") { it.substringAfter('/') }
                    if (codecs.isBlank()) "Este dispositivo no puede reproducir las pistas disponibles."
                    else "Este dispositivo no puede reproducir estas pistas: $codecs."
                }
            }
            dialog.setMessage(message).show()
            return
        }
        val locale = Locale.forLanguageTag("es")
        val labels = tracks.map { (group, track) ->
            val format = group.getTrackFormat(track)
            val language = format.language?.takeUnless { it.isBlank() || it.equals("und", true) }
                ?.let { Locale.forLanguageTag(it.replace('_', '-')).getDisplayLanguage(locale) }
                ?.takeIf(String::isNotBlank)
            val label = listOfNotNull(language, format.label?.takeIf { it.isNotBlank() && !it.equals(language, true) })
                .joinToString(" · ").ifBlank { "Idioma sin identificar" }
            val codec = if (subtitles) null else format.sampleMimeType?.substringAfter('/')
            listOfNotNull(label, codec).joinToString(" · ")
        }
        val counts = labels.groupingBy { it }.eachCount()
        val defaults = if (subtitles) listOf("Automático · preferencia de la app", "Desactivados") else listOf("Automático · preferencia de la app")
        val options = defaults + labels.mapIndexed { index, label ->
            if (counts.getValue(label) > 1 || label == "Idioma sin identificar") "$label · pista ${index + 1}" else label
        }
        val selectedTrack = tracks.indexOfFirst { (group, track) -> group.isTrackSelected(track) }
        val selected = if (selectedTrack >= 0) selectedTrack + defaults.size
            else if (subtitles && C.TRACK_TYPE_TEXT in current.trackSelectionParameters.disabledTrackTypes) 1 else 0
        dialog.setSingleChoiceItems(options.toTypedArray(), selected) { picker, choice ->
            if (player === current) {
                val track = tracks.getOrNull(choice - defaults.size)
                current.trackSelectionParameters = current.trackSelectionParameters.buildUpon().apply {
                    clearOverridesOfType(type)
                    if (subtitles) {
                        setTrackTypeDisabled(type, choice == 1)
                        setPreferredTextLanguage(preferences.preferredSubtitleLanguage.takeIf(String::isNotBlank))
                    }
                    track?.let { (group, trackIndex) ->
                        setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
                    }
                }.build()
                val source = playbackSourceId
                val id = subtitleId
                if (subtitles && source != null && id != null) {
                    val language = if (choice == 1) VodHistory.SUBTITLES_OFF
                        else track?.let { (group, trackIndex) -> group.getTrackFormat(trackIndex).language ?: "und" }
                    vodHistory.setSubtitle(source, id, language)
                }
            }
            picker.dismiss()
        }.show()
    }

    private fun showTvControls() {
        touchControls?.visibility = View.VISIBLE
        playerView.isFocusable = false
        startVodProgressUpdates()
        val bar = vodTimeBar
        if (bar == null || !bar.isEnabled || !bar.requestFocus()) playPause?.requestFocus()
    }

    private fun hideTvControls() {
        stopVodProgressUpdates()
        touchControls?.visibility = View.GONE
        playerView.isFocusable = true
        playerView.requestFocus()
    }

    private fun togglePlayback() {
        player?.let {
            if (isVod && it.playbackState == Player.STATE_ENDED) {
                vodCompleted = false
                vodLastSavedMs = 0
                it.seekTo(0)
                it.play()
            } else it.playWhenReady = !it.playWhenReady
        }
    }

    private fun promptResume() {
        val source = playbackSourceId
        val channel = channels.getOrNull(index)
        val entry = if (source != null && channel != null) vodHistory.find(source, channel.id) else null
        fun startAt(positionMs: Long) {
            vodStarted = true
            vodPositionMs = positionMs
            vodLastSavedMs = positionMs
            play(index)
        }
        if (entry == null) {
            startAt(0)
            return
        }
        resumeDialog = AlertDialog.Builder(this)
            .setTitle("Continuar viendo")
            .setMessage("Posición guardada: ${vodTime(entry.positionMs)}")
            .setPositiveButton("Continuar") { _, _ -> startAt(entry.positionMs) }
            .setNegativeButton("Empezar de nuevo") { _, _ ->
                forgetVodProgress()
                startAt(0)
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun captureVodPosition(current: Player) {
        if (!isVod || !vodStarted || vodCompleted || current.playbackState != Player.STATE_READY ||
            !current.isCurrentMediaItemSeekable) return
        vodPositionMs = current.currentPosition.coerceAtLeast(0)
        vodDurationMs = current.duration
    }

    private fun persistVodProgress() {
        if (!isVod || !vodStarted || vodCompleted || vodPositionMs < VodHistory.MIN_POSITION_MS ||
            vodPositionMs == vodLastSavedMs) return
        val source = playbackSourceId ?: return
        val channel = channels.getOrNull(index) ?: return
        val subtitle = subtitleId ?: channel.id
        val position = if (vodDurationMs > 0) vodPositionMs.coerceAtMost(vodDurationMs) else vodPositionMs
        vodHistory.save(source, channel.id, channel.name, channel.url, subtitle, position)
        vodLastSavedMs = vodPositionMs
    }

    private fun forgetVodProgress() {
        val source = playbackSourceId ?: return
        val channel = channels.getOrNull(index) ?: return
        vodHistory.remove(source, channel.id)
    }

    private fun showVodRecovery(message: String) {
        cancelRecovery()
        persistVodProgress()
        hint.text = message
        showBanner()
        vodErrorDialog = AlertDialog.Builder(this)
            .setTitle("Se interrumpió la reproducción")
            .setMessage("Puedes reintentar desde ${vodTime(vodPositionMs)}.")
            .setPositiveButton("Reintentar") { _, _ ->
                retryAttempt = 0
                restartStream("Reconectando…")
            }
            .setNegativeButton("Volver") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show().apply { setOnDismissListener { vodErrorDialog = null } }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, playlistReceiver, IntentFilter(LocalControlServer.ACTION_PLAYLISTS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        playlistReceiverRegistered = true
        if (!isPlaybackSourceAvailable()) {
            finish()
            return
        }
        if (channels.isEmpty()) {
            hint.text = "El canal ya no está disponible en la lista."
            showBanner()
            return
        }
        registerNetworkMonitor()
        initializePlayer()
        if (isVod && !vodStarted) promptResume() else play(index)
        startVodProgressUpdates()
        retryHandler.postDelayed(healthWatchdog, WATCHDOG_INTERVAL_MS)
    }

    private fun initializePlayer() {
        player = PlayerFactory.create(
            this, preferences, { currentDecoderOverride }, { currentAudioDecoderOverride },
            preferPcmForDolby = isVod && !BuildConfig.IS_MOBILE && vodPreferPcm,
        ).also {
            it.addAnalyticsListener(diagnostics)
            it.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (BuildConfig.DEBUG) android.util.Log.d("OpenStreamPlayback", "Primer fotograma")
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    playPause?.apply {
                        text = if (playWhenReady) "Ⅱ" else "▶"
                        contentDescription = if (playWhenReady) "Pausar" else "Reproducir"
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    val audioFormat = (error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType
                    val dolbyWasSelected = VodAudioPolicy.isDolbyDigital(audioFormat) ||
                        it.currentTracks.groups.any { group ->
                            group.type == C.TRACK_TYPE_AUDIO && (0 until group.length).any { track ->
                                group.isTrackSelected(track) &&
                                    VodAudioPolicy.isDolbyDigital(group.getTrackFormat(track).sampleMimeType)
                            }
                        }
                    if (player === it && isVod && !BuildConfig.IS_MOBILE && vodPreferPcm &&
                        !vodAudioRecoveryAttempted && dolbyWasSelected &&
                        (isAudioOutputFailure(error) || (VodAudioPolicy.isDolbyDigital(audioFormat) && isDecoderFailure(error)))
                    ) {
                        vodAudioRecoveryAttempted = true
                        retryHandler.post { if (player === it) switchVodAudioOutput(false) }
                        return
                    }
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        scheduleRecovery("Volviendo al punto actual del directo…", immediate = retryAttempt == 0)
                        return
                    }
                    val httpError = generateSequence<Throwable>(error) { it.cause }
                        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                        .firstOrNull()
                    if (httpError?.responseCode in setOf(401, 403)) {
                        if (tryNextFallback("Canal rechazado · probando alternativa…")) return
                        scheduleRecovery("Acceso rechazado · revisa las credenciales", unauthorized = true)
                        return
                    }
                    if (isDecoderFailure(error)) {
                        val channel = channels.getOrNull(index) ?: return
                        val isAudio = audioFormat?.startsWith("audio/") == true
                        if (isAudio && currentAudioDecoderOverride != DecoderPreference.SOFTWARE) {
                            stabilityStore.recordAudioDecoderFailure(channel.id, error.errorCodeName)
                            currentAudioDecoderOverride = DecoderPreference.SOFTWARE
                            restartStream("Audio: probando otro decodificador…")
                            return
                        }
                        if (!isAudio && currentDecoderOverride != DecoderPreference.SOFTWARE) {
                            stabilityStore.recordDecoderFailure(channel.id, error.errorCodeName)
                            currentDecoderOverride = DecoderPreference.SOFTWARE
                            restartStream("Vídeo: probando otro decodificador…")
                            return
                        }
                    }
                    val channel = channels.getOrNull(index)
                    if (channel != null) stabilityStore.recordSourceFailure(channel.id, error.errorCodeName)
                    if (tryNextFallback("Canal no disponible · probando alternativa…")) return
                    scheduleRecovery("Error ${error.errorCodeName} · reconectando…")
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        if (!isVod && !hasBeenReady) channels.getOrNull(index)?.let { preferences.recordChannelWatched(it.id) }
                        bufferingSinceMs = 0
                        cancelRecovery()
                        scheduleStableMark()
                        captureVodPosition(it)
                        hasBeenReady = true
                        hint.text = when {
                            isVod && !it.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO) ->
                                "Sin pista de audio activa · abre Audio"
                            isVod -> "OK: controles de reproducción"
                            BuildConfig.IS_MOBILE -> "En directo"
                            else -> "OK: canales    →: controles    ↑↓: cambiar"
                        }
                        showBanner(autoHide = true)
                        if (isVod && !BuildConfig.IS_MOBILE && !vodControlsIntroduced &&
                            it.duration > 0 && canSeekVod(it)
                        ) {
                            vodControlsIntroduced = true
                            if (touchControls?.visibility != View.VISIBLE) {
                                showTvControls()
                                retryHandler.postDelayed(dismissIntroControls, 5_000L)
                            }
                        }
                    } else if (playbackState == Player.STATE_BUFFERING) {
                        stableRunnable?.let(retryHandler::removeCallbacks)
                        stableRunnable = null
                        if (bufferingSinceMs == 0L) {
                            bufferingSinceMs = SystemClock.elapsedRealtime()
                            if (hasBeenReady) adaptAfterRebuffer()
                        }
                        hint.text = if (isVod) "Cargando vídeo…" else "Cargando canal…"
                        showBanner()
                    } else if (playbackState == Player.STATE_ENDED) {
                        if (isVod) {
                            vodCompleted = true
                            vodPositionMs = 0
                            forgetVodProgress()
                            hint.text = "Reproducción finalizada"
                            showBanner(autoHide = true)
                        } else if (!tryNextFallback("El directo terminó · probando alternativa…")) {
                            scheduleRecovery("El directo terminó · intentando volver…")
                        }
                    }
                }
            })
            playerView.player = it
        }
    }

    private fun switchVodAudioOutput(preferPcm: Boolean) {
        val previous = player ?: return
        val item = previous.currentMediaItem ?: return
        val position = previous.currentPosition.coerceAtLeast(0L)
        val resume = previous.playWhenReady
        val selection = previous.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
        vodPreferPcm = preferPcm
        cancelRecovery()
        stableRunnable?.let(retryHandler::removeCallbacks)
        stableRunnable = null
        lastPlaybackPositionMs = C.TIME_UNSET
        stagnantChecks = 0
        bufferingSinceMs = 0L
        playerView.player = null
        player = null
        previous.release()
        initializePlayer()
        player?.apply {
            trackSelectionParameters = selection
            setMediaItem(item, position)
            playWhenReady = resume
            prepare()
        }
        hint.text = if (preferPcm) "Probando salida PCM compatible…" else "Probando salida de audio automática…"
        showBanner(autoHide = true)
    }

    private fun play(newIndex: Int) {
        if (channels.isEmpty()) return
        channelGeneration++
        cancelRecovery()
        stableRunnable?.let(retryHandler::removeCallbacks)
        stableRunnable = null
        index = (newIndex + channels.size) % channels.size
        val channel = channels[index]
        fallbackChannelIds.remove(channel.id)
        if (!isVod && preferences.rememberLastChannel) preferences.lastChannelId = channel.id
        val profile = stabilityStore.get(channel.id)
        currentDecoderOverride = if (profile.forceSoftwareVideo) DecoderPreference.SOFTWARE else null
        currentAudioDecoderOverride = if (profile.forceSoftwareAudio) DecoderPreference.SOFTWARE else null
        val learnedLimit = profile.maxVideoHeight
        val userLimit = preferences.maxVideoHeight
        currentQualityLimit = when {
            learnedLimit > 0 && userLimit > 0 -> minOf(learnedLimit, userLimit)
            learnedLimit > 0 -> learnedLimit
            else -> userLimit
        }
        applyVideoQualityLimit()
        retryAttempt = 0
        hasBeenReady = false
        bufferingSinceMs = 0
        numberBuffer = ""
        numberCommitRunnable?.let(retryHandler::removeCallbacks)
        diagnostics.resetForChannel()
        title.text = if (isVod) channel.name else "${index + 1}  ${channel.name}"
        hint.text = if (isVod) "Cargando vídeo…" else "Cargando canal…"
        showBanner()
        val targetOffset = PlayerFactory.liveOffsetMs(preferences)
        val builder = MediaItem.Builder().setUri(channel.url).setMediaId(channel.id)
        if (!isVod) builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(targetOffset)
                    .setMinOffsetMs((targetOffset - 5_000L).coerceAtLeast(1_000L))
                    .setMaxOffsetMs(targetOffset + 15_000L)
                    .setMinPlaybackSpeed(0.98f)
                    .setMaxPlaybackSpeed(1.02f)
                    .build()
            )
        if (channel.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        player?.apply {
            if (isVod) {
                val source = playbackSourceId
                val id = subtitleId
                val subtitle = if (source != null && id != null) vodHistory.subtitle(source, id) else null
                if (subtitle != null) {
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitle == VodHistory.SUBTITLES_OFF)
                        .apply { if (subtitle != VodHistory.SUBTITLES_OFF) setPreferredTextLanguage(subtitle) }
                        .build()
                }
                setMediaItem(builder.build(), vodPositionMs)
            } else setMediaItem(builder.build())
            prepare()
            playWhenReady = preferences.autoplay
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        retryHandler.removeCallbacks(dismissIntroControls)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isVod && keyCode in setOf(KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)) {
            if (event?.repeatCount == 0) skipVod(if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -10_000L else 10_000L)
            return true
        }
        if (!BuildConfig.IS_MOBILE && guideOverlay.visibility != View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                if (event?.repeatCount == 0) togglePlayback()
                return true
            }
            if (touchControls?.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                (isVod && keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_DOWN))) {
                if (event?.repeatCount == 0) showTvControls()
                return true
            }
        }
        if (isVod) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> { play(index + 1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { play(index - 1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> if (guideOverlay.visibility != View.VISIBLE) { play(index + 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (guideOverlay.visibility != View.VISIBLE) { play(index - 1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (guideOverlay.visibility != View.VISIBLE) { showGuide(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (guideOverlay.visibility != View.VISIBLE) { showGuide(); return true }
            KeyEvent.KEYCODE_MENU -> { if (guideOverlay.visibility == View.VISIBLE) hideGuide() else showGuide(); return true }
            KeyEvent.KEYCODE_INFO -> { toggleDiagnostics(); return true }
            KeyEvent.KEYCODE_SETTINGS -> { startActivity(Intent(this, SettingsActivity::class.java)); return true }
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 && event?.repeatCount == 0) {
            enterChannelNumber(keyCode - KeyEvent.KEYCODE_0)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        stopVodProgressUpdates()
        player?.let(::captureVodPosition)
        persistVodProgress()
        resumeDialog?.dismiss()
        vodErrorDialog?.dismiss()
        if (playlistReceiverRegistered) {
            unregisterReceiver(playlistReceiver)
            playlistReceiverRegistered = false
        }
        retryHandler.removeCallbacksAndMessages(null)
        recoveryRunnable = null
        stableRunnable = null
        bannerHideRunnable = null
        numberCommitRunnable = null
        guideOverlay.visibility = View.GONE
        unregisterNetworkMonitor()
        playerView.player = null
        player?.release()
        player = null
        super.onStop()
    }

    override fun onDestroy() {
        repository.shutdown()
        super.onDestroy()
    }

    private fun adaptAfterRebuffer() {
        val channel = channels.getOrNull(index) ?: return
        val previousLimit = currentQualityLimit
        val profile = stabilityStore.recordRebuffer(channel.id, previousLimit)
        if (profile.maxVideoHeight > 0 && profile.maxVideoHeight != previousLimit) {
            currentQualityLimit = profile.maxVideoHeight
            applyVideoQualityLimit()
            hint.text = "Red inestable · limitando vídeo a ${currentQualityLimit}p"
        }
    }

    private fun applyVideoQualityLimit() {
        val current = player ?: return
        current.trackSelectionParameters = current.trackSelectionParameters.buildUpon().apply {
            if (currentQualityLimit > 0) {
                setMaxVideoSize(currentQualityLimit * 16 / 9, currentQualityLimit)
            } else {
                setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            }
        }.build()
    }

    private fun scheduleStableMark() {
        stableRunnable?.let(retryHandler::removeCallbacks)
        val channelId = channels.getOrNull(index)?.id ?: return
        val generation = channelGeneration
        val task = Runnable {
            if (generation == channelGeneration && channels.getOrNull(index)?.id == channelId && player?.isPlaying == true) {
                stabilityStore.recordStable(channelId)
                retryAttempt = 0
            }
        }
        stableRunnable = task
        retryHandler.postDelayed(task, STABLE_PLAYBACK_MS)
    }

    private fun scheduleRecovery(message: String, unauthorized: Boolean = false, immediate: Boolean = false) {
        if (isVod && (vodErrorDialog != null || unauthorized || !preferences.autoReconnect || retryAttempt >= VOD_MAX_RETRIES)) {
            if (vodErrorDialog == null) showVodRecovery(message)
            return
        }
        if (!preferences.autoReconnect || player == null || channels.isEmpty()) {
            hint.text = message
            return
        }
        if (recoveryRunnable != null && !immediate) return
        cancelRecovery()
        retryAttempt = (retryAttempt + 1).coerceAtMost(1_000_000)
        val delayMs = if (immediate) 0L else RecoveryDelayPolicy.delayMs(
            retryAttempt, preferences.retryCount, preferences.retryDelayMs,
            unauthorized = unauthorized, offline = wasOffline,
        )
        hint.text = "$message · reintento en ${if (delayMs == 0L) 0 else (delayMs + 999L) / 1_000L}s"
        showBanner()
        val generation = channelGeneration
        val task = Runnable {
            recoveryRunnable = null
            if (generation == channelGeneration) restartStream("Reconectando · intento $retryAttempt…")
        }
        recoveryRunnable = task
        retryHandler.postDelayed(task, delayMs)
    }

    private fun cancelRecovery() {
        recoveryRunnable?.let(retryHandler::removeCallbacks)
        recoveryRunnable = null
    }

    private fun showBanner(autoHide: Boolean = false) {
        bannerHideRunnable?.let(retryHandler::removeCallbacks)
        banner.visibility = View.VISIBLE
        if (autoHide) {
            val task = Runnable { banner.visibility = View.GONE }
            bannerHideRunnable = task
            retryHandler.postDelayed(task, preferences.controllerTimeoutMs.toLong().coerceIn(3_000L, 12_000L))
        }
    }

    private fun showGuide() {
        touchControls?.visibility = View.GONE
        playerView.isFocusable = false
        guideOverlay.visibility = View.VISIBLE
        banner.visibility = View.GONE
        refreshGuide()
        val visible = if (guideFavoritesOnly) channels.filter { it.id in preferences.favorites } else channels
        val selected = visible.indexOfFirst { it.id == channels.getOrNull(index)?.id }.coerceAtLeast(0)
        guideList.scrollToPosition(selected)
        guideList.post {
            (guideList.findViewHolderForAdapterPosition(selected)?.itemView ?: guideFilterButton).requestFocus()
        }
    }

    private fun hideGuide() {
        guideOverlay.visibility = View.GONE
        if (BuildConfig.IS_MOBILE) {
            touchControls?.visibility = View.VISIBLE
            playerView.isFocusable = true
            playerView.requestFocus()
        } else hideTvControls()
        showBanner(autoHide = true)
    }

    private fun refreshGuide() {
        val visible = if (guideFavoritesOnly) channels.filter { it.id in preferences.favorites } else channels
        guideFilterButton.text = if (guideFavoritesOnly) "★  Solo favoritos" else "☆  Todos los canales"
        guideEmpty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        val numbers = channels.mapIndexed { position, channel -> channel.id to position + 1 }.toMap()
        guideAdapter.submit(visible, emptyMap(), preferences.favorites, numbers)
    }

    private fun toggleGuideFavorite(channel: Channel) {
        val favorites = preferences.favorites.toMutableSet()
        val added = if (favorites.add(channel.id)) true else { favorites.remove(channel.id); false }
        preferences.favorites = favorites
        android.widget.Toast.makeText(this, if (added) "Añadido a favoritos" else "Quitado de favoritos", android.widget.Toast.LENGTH_SHORT).show()
        refreshGuide()
    }

    private fun enterChannelNumber(digit: Int) {
        numberBuffer = (numberBuffer + digit).takeLast(4)
        hint.text = "Ir al canal $numberBuffer…"
        showBanner()
        numberCommitRunnable?.let(retryHandler::removeCallbacks)
        val task = Runnable {
            val number = numberBuffer.toIntOrNull()
            numberBuffer = ""
            if (number != null && number in 1..channels.size) play(number - 1)
            else {
                hint.text = "Ese número de canal no existe"
                showBanner(autoHide = true)
            }
        }
        numberCommitRunnable = task
        retryHandler.postDelayed(task, 1_500L)
    }

    private fun toggleDiagnostics() {
        diagnosticsVisible = !diagnosticsVisible
        diagnosticsView.visibility = if (diagnosticsVisible) View.VISIBLE else View.GONE
        updateDiagnostics()
    }

    private fun updateDiagnostics() {
        if (!diagnosticsVisible) return
        val current = player ?: return
        val decoderMode = (currentDecoderOverride ?: preferences.videoDecoder).label
        diagnosticsView.text = diagnostics.render(
            bufferedDurationMs = current.totalBufferedDuration,
            liveOffsetMs = current.currentLiveOffset,
            decoderMode = decoderMode,
            qualityLimit = currentQualityLimit,
            networkState = networkState,
        )
    }

    private fun isAudioOutputFailure(error: PlaybackException): Boolean = error.errorCode in setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
    )

    private fun isDecoderFailure(error: PlaybackException): Boolean = error.errorCode in setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
    )

    private fun restartStream(message: String) {
        val current = player ?: return
        val item = current.currentMediaItem ?: return
        hint.text = message
        showBanner()
        bufferingSinceMs = SystemClock.elapsedRealtime()
        stagnantChecks = 0
        lastPlaybackPositionMs = C.TIME_UNSET
        if (isVod) {
            captureVodPosition(current)
            current.setMediaItem(item, vodPositionMs)
        } else current.setMediaItem(item, true)
        current.prepare()
        if (!BuildConfig.IS_MOBILE && !isVod) current.playWhenReady = true
    }

    private fun tryNextFallback(message: String): Boolean {
        while (fallbackChannelIds.isNotEmpty()) {
            val nextId = fallbackChannelIds.removeFirst()
            val nextIndex = channels.indexOfFirst { it.id == nextId }
            if (nextIndex >= 0 && nextIndex != index) {
                hint.text = message
                showBanner()
                play(nextIndex)
                return true
            }
        }
        return false
    }

    private fun isNetworkAvailable(): Boolean {
        val manager = connectivityManager ?: return true
        val network = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun registerNetworkMonitor() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = manager
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                manager.registerDefaultNetworkCallback(networkCallback)
            } else {
                manager.registerNetworkCallback(
                    NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                    networkCallback,
                )
            }
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkMonitor() {
        if (!networkCallbackRegistered) return
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    companion object {
        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_LIVE_URL = "live_url"
        const val EXTRA_LIVE_TITLE = "live_title"
        const val EXTRA_SOURCE_ID = "source_id"
        const val EXTRA_VOD_URL = "vod_url"
        const val EXTRA_VOD_TITLE = "vod_title"
        const val EXTRA_VOD_SUBTITLE_ID = "vod_subtitle_id"
        private const val EXTRA_VOD_POSITION = "vod_position"
        private const val VOD_MAX_RETRIES = 3
        private const val VOD_PROGRESS_REFRESH_MS = 250L
        private const val VOD_PREFER_PCM = "vod_prefer_pcm"
        private const val VOD_AUDIO_RECOVERED = "vod_audio_recovered"
        const val EXTRA_FALLBACK_CHANNEL_IDS = "fallback_channel_ids"
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        private const val MAX_BUFFERING_MS = 40_000L
        private const val INITIAL_FALLBACK_BUFFERING_MS = 12_000L
        private const val MIN_PROGRESS_MS = 250L
        private const val MAX_STAGNANT_CHECKS = 4
        private const val STABLE_PLAYBACK_MS = 120_000L
    }
}
