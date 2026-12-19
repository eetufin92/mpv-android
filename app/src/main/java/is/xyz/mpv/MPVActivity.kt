package `is`.xyz.mpv

import `is`.xyz.mpv.databinding.PlayerBinding
import `is`.xyz.mpv.MPVLib.MpvEvent
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import androidx.appcompat.app.AlertDialog
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.util.Log
import android.media.AudioManager
import android.net.Uri
import android.os.*
import android.os.SystemClock
import android.preference.PreferenceManager.getDefaultSharedPreferences
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.DisplayMetrics
import android.util.Rational
import androidx.core.content.ContextCompat
import android.view.*
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.view.ViewGroup.MarginLayoutParams
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.annotation.LayoutRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import `is`.xyz.mpv.preferences.PreferenceActivity
import java.io.File
import java.lang.IllegalArgumentException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

typealias ActivityResultCallback = (Int, Intent?) -> Unit
typealias StateRestoreCallback = () -> Unit

class MPVActivity : AppCompatActivity(), MPVLib.EventObserver, TouchGesturesObserver {
    // for calls to eventUi() and eventPropertyUi()
    private val eventUiHandler = Handler(Looper.getMainLooper())
    // for use with fadeRunnable1..3
    private val fadeHandler = Handler(Looper.getMainLooper())
    // for use with stopServiceRunnable
    private val stopServiceHandler = Handler(Looper.getMainLooper())

    /**
     * DO NOT USE THIS
     */
    private var activityIsStopped = false

    private var activityIsForeground = true
    private var didResumeBackgroundPlayback = false
    private var userIsOperatingSeekbar = false
    private var isFileLoading = true

    private var toast: Toast? = null

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequestCompat? = null
    private var audioFocusRestore: () -> Unit = {}

    private val psc = Utils.PlaybackStateCache()
    private var mediaSession: MediaSessionCompat? = null
    private val localContentProxy by lazy { LocalContentProxy(applicationContext.contentResolver) }
    private var resolvedContentTitle: String? = null

    private lateinit var binding: PlayerBinding
    private lateinit var gestures: TouchGestures
    private lateinit var scaleGestureDetector: ScaleGestureDetector

    // convenience alias
    private val player get() = binding.player

    private var wasPlayingBeforeSliderScrub = false
    private var lastSliderSeekTimeMs = 0L

    private val seekBarChangeListener = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser)
                return
            val targetSec = progress.toDouble() / SEEK_BAR_PRECISION
            val targetInt = targetSec.roundToInt()
            binding.seekPreviewTxt.text = "${Utils.prettyTime(targetInt)} / ${Utils.prettyTime(psc.durationSec)}"
            updatePlaybackPos(targetInt)

            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastSliderSeekTimeMs >= 250L) {
                if (smoothSeekGesture) {
                    player.timePos = targetSec
                } else {
                    MPVLib.command(arrayOf("seek", "$targetSec", "absolute+keyframes"))
                }
                lastSliderSeekTimeMs = SystemClock.uptimeMillis()
            }
        }

        override fun onStartTrackingTouch(seekBar: SeekBar) {
            userIsOperatingSeekbar = true
            wasPlayingBeforeSliderScrub = !(player.paused ?: true)
            if (wasPlayingBeforeSliderScrub) {
                player.paused = true
            }
            lastSliderSeekTimeMs = 0L
            val curSec = (seekBar.progress.toDouble() / SEEK_BAR_PRECISION).roundToInt()
            binding.seekPreviewTxt.text = "${Utils.prettyTime(curSec)} / ${Utils.prettyTime(psc.durationSec)}"
            binding.seekPreviewTxt.visibility = View.VISIBLE
        }

        override fun onStopTrackingTouch(seekBar: SeekBar) {
            val targetSec = seekBar.progress.toDouble() / SEEK_BAR_PRECISION
            player.timePos = targetSec
            userIsOperatingSeekbar = false
            binding.seekPreviewTxt.visibility = View.GONE
            if (wasPlayingBeforeSliderScrub) {
                player.paused = false
                wasPlayingBeforeSliderScrub = false
            }
            showControls() // re-trigger display timeout
        }
    }

    private var becomingNoisyReceiverRegistered = false
    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS, "noisy")
            }
        }
    }

    // Fade out controls
    private val fadeRunnable = object : Runnable {
        var hasStarted = false
        private val listener = object : AnimatorListenerAdapter() {
            override fun onAnimationStart(animation: Animator) { hasStarted = true }

            override fun onAnimationCancel(animation: Animator) { hasStarted = false }

            override fun onAnimationEnd(animation: Animator) {
                if (hasStarted)
                    hideControls()
                hasStarted = false
            }
        }

        override fun run() {
            binding.topControls.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION)
            binding.topLeftControls.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION)
            binding.controls.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION).setListener(listener)
        }
    }

    // Fade out unlock button
    private val fadeRunnable2 = object : Runnable {
        private val listener = object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                binding.unlockBtn.visibility = View.GONE
            }
        }

        override fun run() {
            binding.unlockBtn.animate().alpha(0f).setDuration(CONTROLS_FADE_DURATION).setListener(listener)
        }
    }

    // Fade out gesture text
    private val fadeRunnable3 = object : Runnable {
        // okay this doesn't actually fade...
        override fun run() {
            binding.gestureTextView.visibility = View.GONE
        }
    }

    private val topPopupHandler = Handler(Looper.getMainLooper())
    private val topPopupHideRunnable = Runnable {
        binding.topPopupContainer.visibility = View.GONE
    }

    private var tapCount = 0
    private var tapIsRight = true
    private val tapHandler = Handler(Looper.getMainLooper())
    private val tapCommitRunnable = Runnable {
        if (tapCount == 1) {
            toggleControls()
        } else if (tapCount >= 2) {
            val baseSeconds = when (tapCount) {
                2 -> 5.0
                3 -> 10.0
                else -> 30.0
            }
            val speed = player.playbackSpeed ?: 1.0
            val fps = (player.estimatedVfFps ?: 30.0).coerceAtLeast(1.0)
            val finalSeconds = max(baseSeconds * speed, 1.0 / fps)
            val direction = if (tapIsRight) 1.0 else -1.0
            val duration = psc.duration / 1000.0
            val curPos = player.timePos ?: (psc.position / 1000.0)
            val maxTarget = if (duration > 0.1) duration - 0.1 else 0.0
            val target = (curPos + direction * finalSeconds).let {
                if (duration > 0.0) it.coerceIn(0.0, maxTarget) else max(0.0, it)
            }
            player.timePos = target
            scheduleTopPopupHide(400L)
        }
        tapCount = 0
    }

    private fun showTopPopup(text: String, isRight: Boolean, isSpeed: Boolean, autoHideMs: Long? = null) {
        topPopupHandler.removeCallbacks(topPopupHideRunnable)
        binding.topPopupIcon.setImageResource(
            when {
                isSpeed -> R.drawable.ic_speed_white_24dp
                isRight -> R.drawable.ic_forward_10_white_24dp
                else -> R.drawable.ic_replay_10_white_24dp
            }
        )
        binding.topPopupText.text = text
        binding.topPopupContainer.visibility = View.VISIBLE
        if (autoHideMs != null) {
            topPopupHandler.postDelayed(topPopupHideRunnable, autoHideMs)
        }
    }

    private fun scheduleTopPopupHide(delayMs: Long) {
        topPopupHandler.removeCallbacks(topPopupHideRunnable)
        topPopupHandler.postDelayed(topPopupHideRunnable, delayMs)
    }

    private fun hideTopPopup() {
        topPopupHandler.removeCallbacks(topPopupHideRunnable)
        binding.topPopupContainer.visibility = View.GONE
    }

    private fun onTapAt(x: Float) {
        val vw = binding.root.width.toFloat().coerceAtLeast(1f)
        val tapOnRight = x > vw / 2f
        if (tapCount > 0 && tapIsRight != tapOnRight) {
            tapCount = 1
        } else {
            tapCount++
        }
        tapIsRight = tapOnRight

        if (tapCount >= 2) {
            val baseSeconds = when (tapCount) {
                2 -> 5.0
                3 -> 10.0
                else -> 30.0
            }
            val speed = player.playbackSpeed ?: 1.0
            val fps = (player.estimatedVfFps ?: 30.0).coerceAtLeast(1.0)
            val finalSeconds = max(baseSeconds * speed, 1.0 / fps)
            val label = if (finalSeconds < 1.0) {
                "${(finalSeconds * 1000).roundToInt()}ms"
            } else {
                String.format(Locale.US, "%.1fs", finalSeconds)
            }
            showTopPopup(if (tapOnRight) "+$label" else "-$label", tapOnRight, isSpeed = false)
        }

        tapHandler.removeCallbacks(tapCommitRunnable)
        tapHandler.postDelayed(tapCommitRunnable, 200L)
    }

    private fun stepOrSeek(direction: Int) {
        val isPaused = player.paused ?: false
        val speed = player.playbackSpeed ?: 1.0
        if (isPaused && speed <= 0.015) {
            MPVLib.command(arrayOf(if (direction > 0) "frame-step" else "frame-back-step"))
        } else {
            MPVLib.command(arrayOf("seek", "${direction * 10}", "relative"))
        }
    }

    private val stopServiceRunnable = Runnable {
        val intent = Intent(this, BackgroundPlaybackService::class.java)
        applicationContext.stopService(intent)
    }

    /* Settings */
    private var statsFPS = false
    private var statsLuaMode = 0 // ==0 disabled, >0 page number

    private var backgroundPlayMode = ""
    private var noUIPauseMode = ""

    private var shouldSavePosition = false

    private var autoRotationMode = ""

    private var controlsAtBottom = true
    private var showMediaTitle = false
    private var useTimeRemaining = false

    private var rememberBrightness = false
    private var lastScreenBrightness = -1

    private var ignoreAudioFocus = false
    private var playlistExitWarning = true
    private var newIntentReplace = false

    private var smoothSeekGesture = false
    /* * */

    @SuppressLint("ClickableViewAccessibility")
    private fun initListeners() {
        with (binding) {
            cycleAudioBtn.setOnClickListener { pickAudio() }
            cycleSubsBtn.setOnClickListener { pickTracks() }
            rewindBtn.setOnClickListener { stepOrSeek(-1) }
            playBtn.setOnClickListener { player.cyclePause() }
            forwardBtn.setOnClickListener { stepOrSeek(1) }
            cycleDecoderBtn.setOnClickListener { pickDecoder() }
            speedControlContainer.setOnClickListener { pickSpeed() }
            cycleSpeedBtn.setOnClickListener { pickSpeed() }
            muteBtn.setOnClickListener { toggleMute() }
            videoSettingsBtn.setOnClickListener { openVideoSettings() }
            mediaInfoBtn.setOnClickListener { openMediaInfo() }
            topLockBtn.setOnClickListener { lockUI() }
            topPiPBtn.setOnClickListener { goIntoPiP() }
            topOrientationBtn.setOnClickListener { cycleOrientation() }
            unlockBtn.setOnClickListener { unlockUI() }
            playbackDurationTxt.setOnClickListener {
                useTimeRemaining = !useTimeRemaining
                updatePlaybackPos(psc.positionSec)
                updatePlaybackDuration(psc.durationSec)
            }

            playbackSeekbar.setOnSeekBarChangeListener(seekBarChangeListener)
        }

        binding.root.setOnTouchListener { _, e ->
            if (lockedUI) {
                false
            } else {
                scaleGestureDetector.onTouchEvent(e)
                val now = SystemClock.uptimeMillis()
                val inPinchCooldown = (now - lastScaleEndTime) <= 300

                if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                    gestures.reset()
                    if (isDoubleSpeedActive) {
                        onPropertyChange(PropertyChange.DoubleSpeed, 0f)
                    }
                }

                if (scaleGestureDetector.isInProgress || e.pointerCount >= 2 || inPinchCooldown) {
                    if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                        if (isDoubleSpeedActive) {
                            onPropertyChange(PropertyChange.DoubleSpeed, 0f)
                        }
                    }
                    true
                } else {
                    gestures.onTouchEvent(e)
                }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.outside) { v, windowInsets ->
            // guidance: https://medium.com/androiddevelopers/gesture-navigation-handling-visual-overlaps-4aed565c134c
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updateLayoutParams<MarginLayoutParams> {
                // avoid system bars and cutout
                leftMargin = insets.left
                topMargin = insets.top
                bottomMargin = insets.bottom
                rightMargin = insets.right
            }
            WindowInsetsCompat.CONSUMED
        }

        onBackPressedDispatcher.addCallback(this) {
            onBackPressedImpl()
        }

        addOnPictureInPictureModeChangedListener { info ->
            onPiPModeChangedImpl(info.isInPictureInPictureMode)
        }
    }

    private var speedBeforeDoubleSpeed = 1.0
    private var isDoubleSpeedActive = false

    private var viewScale = 1.0f
    private var viewTranslationX = 0.0f
    private var viewTranslationY = 0.0f
    private var prevFocusX = 0.0f
    private var prevFocusY = 0.0f

    private fun applyVideoTransform(scale: Float, tx: Float, ty: Float) {
        val clampedScale = scale.coerceIn(MIN_VIDEO_SCALE, MAX_VIDEO_SCALE)
        val vw = binding.root.width.toFloat()
        val vh = binding.root.height.toFloat()
        val maxTx = if (vw > 0f) (vw * clampedScale + vw) / 2f else 0f
        val maxTy = if (vh > 0f) (vh * clampedScale + vh) / 2f else 0f

        viewScale = clampedScale
        viewTranslationX = tx.coerceIn(-maxTx, maxTx)
        viewTranslationY = ty.coerceIn(-maxTy, maxTy)

        player.scaleX = viewScale
        player.scaleY = viewScale
        player.translationX = viewTranslationX
        player.translationY = viewTranslationY
    }

    private fun resetVideoTransform() {
        applyVideoTransform(1.0f, 0.0f, 0.0f)
    }

    private var playbackHasStarted = false
    private var lastScaleEndTime = 0L
    private var onloadCommands = mutableListOf<Array<String>>()

    // Activity lifetime

    override fun onCreate(icicle: Bundle?) {
        super.onCreate(icicle)

        // Do these here and not in MainActivity because mpv can be launched from a file browser
        Utils.copyAssets(this)
        BackgroundPlaybackService.createNotificationChannel(this)

        binding = PlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Init controls to be hidden and view fullscreen
        hideControls()

        // Initialize listeners for the player view
        initListeners()

        gestures = TouchGestures(this)
        scaleGestureDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                gestures.reset()
                mightWantToToggleControls = false
                if (isDoubleSpeedActive) {
                    onPropertyChange(PropertyChange.DoubleSpeed, 0f)
                }

                val vw = binding.root.width.toFloat()
                val vh = binding.root.height.toFloat()
                if (vw <= 0f || vh <= 0f) return false

                prevFocusX = detector.focusX
                prevFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val vw = binding.root.width.toFloat()
                val vh = binding.root.height.toFloat()
                if (vw <= 0f || vh <= 0f) return true

                val cx = vw / 2f
                val cy = vh / 2f
                val oldScale = viewScale
                val newScale = (oldScale * detector.scaleFactor).coerceIn(MIN_VIDEO_SCALE, MAX_VIDEO_SCALE)
                val k = newScale / oldScale

                val fx = detector.focusX
                val fy = detector.focusY
                val newTx = (fx - cx) - k * (prevFocusX - cx - viewTranslationX)
                val newTy = (fy - cy) - k * (prevFocusY - cy - viewTranslationY)

                applyVideoTransform(newScale, newTx, newTy)
                prevFocusX = fx
                prevFocusY = fy
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                lastScaleEndTime = SystemClock.uptimeMillis()
                super.onScaleEnd(detector)
            }
        }).apply {
            isQuickScaleEnabled = false
        }

        // set up initial UI state
        readSettings()
        onConfigurationChanged(resources.configuration)
        run {
            // edge-to-edge & immersive mode
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
            binding.topPiPBtn.visibility = View.GONE
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN))
            binding.topLockBtn.visibility = View.GONE

        if (showMediaTitle)
            binding.controlsTitleGroup.visibility = View.VISIBLE

        updateOrientation(true)

        // Parse the intent
        resolvedContentTitle = null
        val filepath = parsePathFromIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) {
            parseIntentExtras(intent.extras)
        } else {
            onloadCommands.clear()
        }
        val contentTitle = resolvedContentTitle
        if (!contentTitle.isNullOrEmpty() && onloadCommands.none { it.size >= 2 && it[1] == "file-local-options/force-media-title" }) {
            onloadCommands.add(arrayOf("set", "file-local-options/force-media-title", contentTitle))
        }

        if (filepath == null) {
            Log.e(TAG, "No file given, exiting")
            showToast(getString(R.string.error_no_file))
            finishWithResult(RESULT_CANCELED)
            return
        }

        player.addObserver(this)
        player.initialize(filesDir.path, cacheDir.path)
        player.playFile(filepath)

        mediaSession = initMediaSession()
        updateMediaSession()
        with (BackgroundPlaybackService) {
            mediaToken = mediaSession?.sessionToken
            thumbnailChanged = {
                updateMediaSession()
            }
        }

        updateScreenBrightness()

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val audioSessionId = audioManager!!.generateAudioSessionId()
        if (audioSessionId != AudioManager.ERROR)
            player.setAudioSessionId(audioSessionId)
        else
            Log.w(TAG, "AudioManager.generateAudioSessionId() returned error")

        volumeControlStream = STREAM_TYPE
    }

    private fun finishWithResult(code: Int, includeTimePos: Boolean = false) {
        // Refer to http://mpv-android.github.io/mpv-android/intent.html
        // FIXME: should track end-file events to accurately report OK vs CANCELED
        if (isFinishing) // only count first call
            return
        val result = Intent(RESULT_INTENT)
        result.data = if (intent.data?.scheme == "file") null else intent.data
        if (includeTimePos) {
            result.putExtra("position", psc.position.toInt())
            result.putExtra("duration", psc.duration.toInt())
        }
        setResult(code, result)
        finish()
    }

    override fun onDestroy() {
        Log.v(TAG, "Exiting.")

        // Suppress any further callbacks
        activityIsForeground = false
        tapHandler.removeCallbacksAndMessages(null)
        topPopupHandler.removeCallbacksAndMessages(null)

        if (becomingNoisyReceiverRegistered) {
            unregisterReceiver(becomingNoisyReceiver)
            becomingNoisyReceiverRegistered = false
        }

        with (BackgroundPlaybackService) {
            mediaToken = null
            thumbnailChanged = null
        }
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null

        audioFocusRequest?.let {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager!!, it)
        }
        audioFocusRequest = null

        // take the background service with us
        stopServiceRunnable.run()

        player.removeObserver(this)
        player.destroy()
        localContentProxy.close()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        Log.v(TAG, "onNewIntent($intent)")
        super.onNewIntent(intent)

        // Happens when mpv is still running (not necessarily playing) and the user selects a new
        // file to be played from another app
        resolvedContentTitle = null
        val filepath = intent?.let { parsePathFromIntent(it) }
        if (filepath == null) {
            return
        }
        if (intent.action == Intent.ACTION_VIEW) {
            parseIntentExtras(intent.extras)
        } else {
            onloadCommands.clear()
        }
        val contentTitle = resolvedContentTitle
        if (!contentTitle.isNullOrEmpty() && onloadCommands.none { it.size >= 2 && it[1] == "file-local-options/force-media-title" }) {
            onloadCommands.add(arrayOf("set", "file-local-options/force-media-title", contentTitle))
        }

        if (!activityIsForeground && didResumeBackgroundPlayback) {
            if (this.newIntentReplace) {
                MPVLib.command(arrayOf("loadfile", filepath, "replace"))
                showToast(getString(R.string.notice_file_play))
            } else {
                MPVLib.command(arrayOf("loadfile", filepath, "append"))
                showToast(getString(R.string.notice_file_appended))
            }
            moveTaskToBack(true)
        } else {
            MPVLib.command(arrayOf("loadfile", filepath))
        }
    }

    private fun updateAudioPresence() {
        val haveAudio = MPVLib.getPropertyBoolean("current-tracks/audio/selected")
        if (haveAudio == null) {
            // If we *don't know* if there's an active audio track then don't update to avoid
            // spurious UI changes. The property will become available again later.
            return
        }
        isPlayingAudio = (haveAudio && MPVLib.getPropertyBoolean("mute") != true)
    }

    private fun isPlayingAudioOnly(): Boolean {
        if (!isPlayingAudio)
            return false
        val image = MPVLib.getPropertyString("current-tracks/video/image")
        return image.isNullOrEmpty() || image == "yes"
    }

    private fun shouldBackground(): Boolean {
        if (isFinishing) // about to exit?
            return false
        return true
    }

    override fun onPause() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (isInMultiWindowMode || isInPictureInPictureMode) {
                Log.v(TAG, "Going into multi-window mode")
                super.onPause()
                return
            }
        }

        onPauseImpl()
    }

    private fun tryStartForegroundService(intent: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, e)
                return false
            }
        } else {
            ContextCompat.startForegroundService(this, intent)
        }
        return true
    }

    private fun onPauseImpl() {
        val shouldBackground = shouldBackground()

        activityIsForeground = false
        eventUiHandler.removeCallbacksAndMessages(null)
        if (isFinishing) {
            savePosition()
            // tell mpv to shut down so that any other property changes or such are ignored,
            // preventing useless busywork
            MPVLib.command(arrayOf("stop"))
        } else if (!shouldBackground) {
            player.paused = true
            // clear any old thumbnails
            BackgroundPlaybackService.thumbnail = null
            updateMediaSession()
        }
        writeSettings()
        super.onPause()

        didResumeBackgroundPlayback = shouldBackground
        if (shouldBackground) {
            Log.v(TAG, "Resuming playback in background")
            stopServiceHandler.removeCallbacks(stopServiceRunnable)
            val serviceIntent = Intent(this, BackgroundPlaybackService::class.java)
            if (!tryStartForegroundService(serviceIntent)) {
                didResumeBackgroundPlayback = false
                player.paused = true
            }
        }
    }

    private fun readSettings() {
        // FIXME: settings should be in their own class completely
        val prefs = getDefaultSharedPreferences(applicationContext)
        val getString: (String, Int) -> String = { key, defaultRes ->
            prefs.getString(key, resources.getString(defaultRes))!!
        }

        gestures.syncSettings(prefs, resources)

        val statsMode = prefs.getString("stats_mode", "") ?: ""
        this.statsFPS = statsMode == "native_fps"
        this.statsLuaMode = if (statsMode.startsWith("lua"))
            statsMode.removePrefix("lua").toInt()
        else
            0
        this.backgroundPlayMode = getString("background_play", R.string.pref_background_play_default)
        this.noUIPauseMode = getString("no_ui_pause", R.string.pref_no_ui_pause_default)
        this.shouldSavePosition = prefs.getBoolean("save_position", false)
        if (this.autoRotationMode != "manual") // don't reset
            this.autoRotationMode = getString("auto_rotation", R.string.pref_auto_rotation_default)
        this.controlsAtBottom = prefs.getBoolean("bottom_controls", true)
        this.showMediaTitle = prefs.getBoolean("display_media_title", false)
        this.useTimeRemaining = prefs.getBoolean("use_time_remaining", false)
        this.rememberBrightness = prefs.getBoolean("remember_brightness", false)
        this.lastScreenBrightness = if (this.rememberBrightness)
            prefs.getInt("last_screen_brightness", -1)
        else
            -1
        this.ignoreAudioFocus = prefs.getBoolean("ignore_audio_focus", false)
        this.playlistExitWarning = prefs.getBoolean("playlist_exit_warning", true)
        this.newIntentReplace = prefs.getBoolean("new_intent_replace", false)
        this.smoothSeekGesture = prefs.getBoolean("seek_gesture_smooth", true)
    }

    private fun writeSettings() {
        val prefs = getDefaultSharedPreferences(applicationContext)

        with (prefs.edit()) {
            putBoolean("use_time_remaining", useTimeRemaining)
            if (rememberBrightness)
                putInt("last_screen_brightness", lastScreenBrightness)
            else
                remove("last_screen_brightness")
            commit()
        }
    }

    override fun onStart() {
        super.onStart()
        activityIsStopped = false
    }

    override fun onStop() {
        super.onStop()
        activityIsStopped = true
    }

    override fun onResume() {
        // If we weren't actually in the background (e.g. multi window mode), don't reinitialize stuff
        if (activityIsForeground) {
            super.onResume()
            return
        }

        if (lockedUI) { // precaution
            Log.w(TAG, "resumed with locked UI, unlocking")
            unlockUI()
        }

        // Init controls to be hidden and view fullscreen
        hideControls()
        readSettings()

        activityIsForeground = true
        // stop background service with a delay
        stopServiceHandler.removeCallbacks(stopServiceRunnable)
        stopServiceHandler.postDelayed(stopServiceRunnable, 1000L)

        refreshUi()

        super.onResume()
    }

    private fun savePosition() {
        if (!shouldSavePosition)
            return
        if (MPVLib.getPropertyBoolean("eof-reached") ?: true) {
            Log.d(TAG, "player indicates EOF, not saving watch-later config")
            return
        }
        MPVLib.command(arrayOf("write-watch-later-config"))
    }

    /**
     * Requests or abandons audio focus and noisy receiver depending on the playback state.
     * @warning Call from event thread, not UI thread
     */
    private fun handleAudioFocus() {
        if ((psc.pause && !psc.cachePause) || !isPlayingAudio) {
            if (becomingNoisyReceiverRegistered)
                unregisterReceiver(becomingNoisyReceiver)
            becomingNoisyReceiverRegistered = false
            // TODO: could abandon audio focus after a timeout
        } else {
            if (!becomingNoisyReceiverRegistered)
                registerReceiver(
                    becomingNoisyReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                )
            becomingNoisyReceiverRegistered = true
            // (re-)request audio focus
            // Note that this will actually request focus every time the user unpauses, refer to discussion in #1066
            if (requestAudioFocus()) {
                onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN, "request")
            } else {
                onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS, "request")
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        val manager = audioManager ?: return false
        val req = audioFocusRequest ?:
            with(AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN)) {
            setAudioAttributes(with(AudioAttributesCompat.Builder()) {
                // N.B.: libmpv may use different values in ao_audiotrack, but here we always pretend to be music.
                setUsage(AudioAttributesCompat.USAGE_MEDIA)
                setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC)
                build()
            })
            setOnAudioFocusChangeListener {
                onAudioFocusChange(it, "callback")
            }
            build()
        }
        val res = AudioManagerCompat.requestAudioFocus(manager, req)
        if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = req
            return true
        }
        return false
    }

    // This handles both "real" audio focus changes by the callbacks, which aren't
    // really used anymore after Android 12 (except for AUDIOFOCUS_LOSS),
    // as well as actions equivalent to a focus change that we make up ourselves.
    private fun onAudioFocusChange(type: Int, source: String) {
        Log.v(TAG, "Audio focus changed: $type ($source)")
        if (ignoreAudioFocus || isFinishing)
            return
        when (type) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // loss can occur in addition to ducking, so remember the old callback
                val oldRestore = audioFocusRestore
                val wasPlayerPaused = player.paused ?: false
                player.paused = true
                audioFocusRestore = {
                    oldRestore()
                    if (!wasPlayerPaused) player.paused = false
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                MPVLib.command(arrayOf("multiply", "volume", AUDIO_FOCUS_DUCKING.toString()))
                audioFocusRestore = {
                    val inv = 1f / AUDIO_FOCUS_DUCKING
                    MPVLib.command(arrayOf("multiply", "volume", inv.toString()))
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                audioFocusRestore()
                audioFocusRestore = {}
            }
        }
    }

    // UI

    /** dpad navigation */
    private var btnSelected = -1

    private var mightWantToToggleControls = false

    /** true if we're actually outputting any audio (includes the mute state, but not pausing) */
    private var isPlayingAudio = false

    private var useAudioUI = false

    private var lockedUI = false

    private fun pauseForDialog(): StateRestoreCallback {
        val useKeepOpen = when (noUIPauseMode) {
            "always" -> true
            "audio-only" -> isPlayingAudioOnly()
            else -> false // "never"
        }
        if (useKeepOpen) {
            // don't pause but set keep-open so mpv doesn't exit while the user is doing stuff
            val oldValue = MPVLib.getPropertyString("keep-open")
            MPVLib.setPropertyBoolean("keep-open", true)
            return {
                oldValue?.also { MPVLib.setPropertyString("keep-open", it) }
            }
        }

        // Pause playback during UI dialogs
        val wasPlayerPaused = player.paused ?: true
        player.paused = true
        return {
            if (!wasPlayerPaused)
                player.paused = false
        }
    }

    private fun updateStats() {
        if (!statsFPS)
            return
        binding.statsTextView.text = getString(R.string.ui_fps, player.estimatedVfFps)
    }

    private fun controlsShouldBeVisible(): Boolean {
        if (lockedUI)
            return false
        return useAudioUI || btnSelected != -1 || userIsOperatingSeekbar
    }

    /** Make controls visible, also controls the timeout until they fade. */
    private fun showControls() {
        if (lockedUI) {
            Log.w(TAG, "cannot show UI in locked mode")
            return
        }

        // remove all callbacks that were to be run for fading
        fadeHandler.removeCallbacks(fadeRunnable)
        binding.controls.animate().cancel()
        binding.topControls.animate().cancel()
        binding.topLeftControls.animate().cancel()

        // reset controls alpha to be visible
        binding.controls.alpha = 1f
        binding.topControls.alpha = 1f
        binding.topLeftControls.alpha = 1f

        if (binding.controls.visibility != View.VISIBLE) {
            binding.controls.visibility = View.VISIBLE
            binding.topControls.visibility = View.VISIBLE
            binding.topLeftControls.visibility = View.VISIBLE

            if (this.statsFPS) {
                updateStats()
                binding.statsTextView.visibility = View.VISIBLE
            }

            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.show(WindowInsetsCompat.Type.navigationBars())
        }

        // add a new callback to hide the controls once again
        if (!controlsShouldBeVisible())
            fadeHandler.postDelayed(fadeRunnable, CONTROLS_DISPLAY_TIMEOUT)
    }

    /** Hide controls instantly */
    fun hideControls() {
        if (controlsShouldBeVisible())
            return
        // use GONE here instead of INVISIBLE (which makes more sense) because of Android bug with surface views
        // see http://stackoverflow.com/a/12655713/2606891
        binding.controls.visibility = View.GONE
        binding.topControls.visibility = View.GONE
        binding.topLeftControls.visibility = View.GONE
        binding.statsTextView.visibility = View.GONE

        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
    }

    /** Start fading out the controls */
    private fun hideControlsFade() {
        fadeHandler.removeCallbacks(fadeRunnable)
        fadeHandler.post(fadeRunnable)
    }

    /**
     * Toggle visibility of controls (if allowed)
     * @return future visibility state
     */
    private fun toggleControls(): Boolean {
        if (lockedUI)
            return false
        if (controlsShouldBeVisible())
            return true
        return if (binding.controls.visibility == View.VISIBLE && !fadeRunnable.hasStarted) {
            hideControlsFade()
            false
        } else {
            showControls()
            true
        }
    }

    private fun showUnlockControls() {
        fadeHandler.removeCallbacks(fadeRunnable2)
        binding.unlockBtn.animate().setListener(null).cancel()

        binding.unlockBtn.alpha = 1f
        binding.unlockBtn.visibility = View.VISIBLE

        fadeHandler.postDelayed(fadeRunnable2, CONTROLS_DISPLAY_TIMEOUT)
    }

    override fun dispatchKeyEvent(ev: KeyEvent): Boolean {
        if (lockedUI) {
            showUnlockControls()
            return super.dispatchKeyEvent(ev)
        }

        // try built-in event handler first, forward all other events to libmpv
        val handled = interceptDpad(ev) ||
                (ev.action == KeyEvent.ACTION_DOWN && interceptKeyDown(ev)) ||
                player.onKey(ev)
        if (handled) {
            return true
        }
        return super.dispatchKeyEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent?): Boolean {
        if (lockedUI)
            return super.dispatchGenericMotionEvent(ev)

        if (ev != null && ev.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            if (player.onPointerEvent(ev))
                return true
            // keep controls visible when mouse moves
            if (ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE)
                showControls()
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (lockedUI) {
            if (ev.action == MotionEvent.ACTION_UP || ev.action == MotionEvent.ACTION_DOWN)
                showUnlockControls()
            return super.dispatchTouchEvent(ev)
        }

        if (super.dispatchTouchEvent(ev)) {
            // reset delay if the event has been handled
            if (binding.controls.visibility == View.VISIBLE && !fadeRunnable.hasStarted)
                showControls()
            if (ev.action == MotionEvent.ACTION_UP)
                return true
        }
        return true
    }

    /**
     * Returns views eligible for dpad button navigation
     */
    private fun dpadButtons(): Sequence<View> {
        val groups = arrayOf(binding.controlsButtonGroup, binding.topLeftControls, binding.topControls)
        return sequence {
            for (g in groups) {
                for (i in 0 until g.childCount) {
                    val view = g.getChildAt(i)
                    if (view.isEnabled && view.isVisible && view.isFocusable)
                        yield(view)
                }
            }
        }
    }

    private fun interceptDpad(ev: KeyEvent): Boolean {
        if (btnSelected == -1) { // UP and DOWN are always grabbed and overridden
            when (ev.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (ev.action == KeyEvent.ACTION_DOWN) { // activate dpad navigation
                        btnSelected = 0
                        updateSelectedDpadButton()
                        showControls()
                    }
                    return true
                }
            }
            return false
        }

        // this runs when dpad navigation is active:
        when (ev.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (ev.action == KeyEvent.ACTION_DOWN) { // deactivate dpad navigation
                    btnSelected = -1
                    updateSelectedDpadButton()
                    hideControlsFade()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (ev.action == KeyEvent.ACTION_DOWN) {
                    btnSelected = (btnSelected + 1) % dpadButtons().count()
                    updateSelectedDpadButton()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (ev.action == KeyEvent.ACTION_DOWN) {
                    val count = dpadButtons().count()
                    btnSelected = (count + btnSelected - 1) % count
                    updateSelectedDpadButton()
                }
                return true
            }
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> {
                if (ev.action == KeyEvent.ACTION_UP) {
                    val view = dpadButtons().elementAtOrNull(btnSelected)
                    // 500ms appears to be the standard
                    if (ev.eventTime - ev.downTime > 500L)
                        view?.performLongClick()
                    else
                        view?.performClick()
                }
                return true
            }
        }
        return false
    }

    private fun updateSelectedDpadButton() {
        val colorFocused = ContextCompat.getColor(this, R.color.tint_btn_bg_focused)
        val colorNoFocus = ContextCompat.getColor(this, R.color.tint_btn_bg_nofocus)

        dpadButtons().forEachIndexed { i, child ->
            if (i == btnSelected)
                child.setBackgroundColor(colorFocused)
            else
                child.setBackgroundColor(colorNoFocus)
        }
    }

    private fun interceptKeyDown(event: KeyEvent): Boolean {
        // intercept some keys to provide functionality "native" to
        // mpv-android even if libmpv already implements these
        var unhandled = 0

        when (event.unicodeChar.toChar()) {
            // (overrides a default binding)
            'j' -> cycleSub()
            '#' -> cycleAudio()

            else -> unhandled++
        }
        // Note: dpad center is bound according to how Android TV apps should generally behave,
        // see <https://developer.android.com/docs/quality-guidelines/tv-app-quality>.
        // Due to implementation inconsistencies enter and numpad enter need to perform the same
        // function (issue #963).
        when (event.keyCode) {
            // (no default binding)
            KeyEvent.KEYCODE_CAPTIONS -> cycleSub()
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> cycleAudio()
            KeyEvent.KEYCODE_INFO -> toggleControls()
            KeyEvent.KEYCODE_MENU -> openTopMenu()
            KeyEvent.KEYCODE_GUIDE -> openTopMenu()
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> player.cyclePause()

            // (overrides a default binding)
            KeyEvent.KEYCODE_ENTER -> player.cyclePause()

            else -> unhandled++
        }

        return unhandled < 2
    }

    private fun onBackPressedImpl() {
        if (lockedUI)
            return showUnlockControls()

        val notYetPlayed = psc.playlistCount - psc.playlistPos - 1
        if (notYetPlayed <= 0 || !playlistExitWarning) {
            finishWithResult(RESULT_OK, true)
            return
        }

        val restore = pauseForDialog()
        with (AlertDialog.Builder(this)) {
            setMessage(getString(R.string.exit_warning_playlist, notYetPlayed))
            setPositiveButton(R.string.dialog_yes) { dialog, _ ->
                dialog.dismiss()
                finishWithResult(RESULT_OK, true)
            }
            setNegativeButton(R.string.dialog_no) { dialog, _ ->
                dialog.dismiss()
                restore()
            }
            create().show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = windowManager.currentWindowMetrics
            gestures.setMetrics(wm.bounds.width().toFloat(), wm.bounds.height().toFloat())
        } else @Suppress("DEPRECATION") {
            val dm = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(dm)
            gestures.setMetrics(dm.widthPixels.toFloat(), dm.heightPixels.toFloat())
        }

        // Adjust control margins
        binding.controls.updateLayoutParams<MarginLayoutParams> {
            bottomMargin = if (!controlsAtBottom) {
                Utils.convertDp(this@MPVActivity, 60f)
            } else {
                0
            }
            leftMargin = if (!controlsAtBottom) {
                Utils.convertDp(this@MPVActivity, if (isLandscape) 60f else 24f)
            } else {
                0
            }
            rightMargin = leftMargin
        }
        // Re-clamp zoom/pan after layout settles on orientation/bounds change
        binding.root.post {
            applyVideoTransform(viewScale, viewTranslationX, viewTranslationY)
        }
    }

    private fun onPiPModeChangedImpl(state: Boolean) {
        Log.v(TAG, "onPiPModeChanged($state)")
        if (state) {
            lockedUI = true
            resetVideoTransform()
            hideControls()
            return
        }

        unlockUI()
        // For whatever stupid reason Android provides no good detection for when PiP is exited
        // so we have to do this shit <https://stackoverflow.com/questions/43174507/#answer-56127742>
        // If we don't exit the activity here it will stick around and not be retrievable from the
        // recents screen, or react to onNewIntent().
        if (activityIsStopped) {
            // Note: On Android 12 or older there's another bug with this: the result will not
            // be delivered to the calling activity and is instead instantly returned the next
            // time, which makes it looks like the file picker is broken.
            finishWithResult(RESULT_OK, true)
        }
    }

    private fun playlistPrev() = MPVLib.command(arrayOf("playlist-prev"))
    private fun playlistNext() = MPVLib.command(arrayOf("playlist-next"))

    private fun showToast(msg: String, cancel: Boolean = false) {
        if (cancel)
            toast?.cancel()
        toast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).apply {
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, 0)
            show()
        }
    }

    // Intent/Uri parsing

    private fun parsePathFromIntent(intent: Intent): String? {
        fun safeResolveUri(u: Uri?): String? {
            return if (u != null && u.isHierarchical && !u.isRelative)
                resolveUri(u)
            else null
        }

        return when (intent.action) {
            Intent.ACTION_VIEW -> {
                // Normal file open or URL view
                intent.data?.let { resolveUri(it) }
            }

            Intent.ACTION_SEND -> {
                // Handle single shared file or text link
                var parsed = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (parsed == null) {
                    parsed = intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
                        Uri.parse(it.trim())
                    }
                }

                safeResolveUri(parsed)
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                // Multiple shared files
                val uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (!uris.isNullOrEmpty()) {
                    val paths = uris.mapNotNull { uri ->
                        safeResolveUri(uri)
                    }
                    if (paths.size == 1) {
                        return paths[0]
                    } else if (!paths.isEmpty()) {
                        // Use a memory playlist
                        val memoryUri = Utils.makeMemoryPlaylist(paths)
                        Log.v(TAG, "Created memory playlist URI (${paths.size})")
                        return memoryUri
                    }
                }
                return null
            }

            else -> {
                // Custom intent from MainScreenFragment
                intent.getStringExtra("filepath")
            }
        }
    }

    private fun resolveUri(data: Uri): String? {
        val filepath = when (data.scheme) {
            "file" -> data.path
            "content" -> translateContentUri(data)
            // mpv supports data URIs but needs data:// to pass it through correctly
            "data" -> "data://${data.schemeSpecificPart}"
            "http", "https", "rtmp", "rtmps", "rtp", "rtsp", "mms", "mmst", "mmsh",
            "tcp", "udp", "lavf", "ftp"
            -> data.toString()
            else -> null
        }

        if (filepath == null)
            Log.e(TAG, "unknown scheme: ${data.scheme}")
        return filepath
    }

    private fun translateContentUri(uri: Uri): String {
        val resolver = applicationContext.contentResolver
        Log.v(TAG, "Resolving content URI: $uri")
        if (LocalContentProxy.isLikelyLocalAuthority(uri.authority)) {
            try {
                resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    // See if we can skip the indirection and read the real file directly
                    val path = Utils.findRealPath(pfd.fd)
                    if (path != null) {
                        Log.v(TAG, "Found real file path: $path")
                        return path
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open content fd: $e")
            }
        }

        return try {
            val entry = localContentProxy.register(uri)
            if (resolvedContentTitle == null && !entry.displayName.isNullOrEmpty()) {
                resolvedContentTitle = entry.displayName
            }
            entry.url
        } catch (e: Exception) {
            Log.e(TAG, "Failed to proxy content URI, falling back to ffmpeg: $e")
            uri.toString()
        }
    }

    private fun parseIntentExtras(extras: Bundle?) {
        onloadCommands.clear()
        if (extras == null)
            return

        fun pushOption(key: String, value: String) {
            onloadCommands.add(arrayOf("set", "file-local-options/${key}", value))
        }

        // Refer to http://mpv-android.github.io/mpv-android/intent.html
        // Note: these only apply to the first file, it's not clear what the semantics for a
        // playlist should be.

        if (extras.getByte("decode_mode") == 2.toByte())
            pushOption("hwdec", "no")
        if (extras.containsKey("subs")) {
            val subList = Utils.getParcelableArray<Uri>(extras, "subs")
            val subsToEnable = Utils.getParcelableArray<Uri>(extras, "subs.enable")

            for (suburi in subList) {
                val subfile = resolveUri(suburi) ?: continue
                val flag = if (subsToEnable.any { it == suburi }) "select" else "auto"

                Log.v(TAG, "Adding subtitles from intent extras: $subfile")
                onloadCommands.add(arrayOf("sub-add", subfile, flag))
            }
        }
        extras.getInt("position", 0).let {
            if (it > 0)
                pushOption("start", "${it / 1000f}")
        }
        extras.getString("title", "").let {
            if (!it.isNullOrEmpty())
                pushOption("force-media-title", it)
        }
        // TODO: `headers` would be good, maybe `tls_verify`
    }

    // UI (Part 2)

    data class TrackData(val trackId: Int, val trackType: String)
    private fun trackSwitchNotification(f: () -> TrackData) {
        val (track_id, track_type) = f()
        val trackPrefix = when (track_type) {
            "audio" -> getString(R.string.track_audio)
            "sub"   -> getString(R.string.track_subs)
            "video" -> "Video"
            else    -> "???"
        }

        val msg = if (track_id == -1) {
            "$trackPrefix ${getString(R.string.track_off)}"
        } else {
            val trackName = player.tracks[track_type]?.firstOrNull{ it.mpvId == track_id }?.name ?: "???"
            "$trackPrefix $trackName"
        }
        showToast(msg, true)
    }

    private fun cycleAudio() = trackSwitchNotification {
        player.cycleAudio(); TrackData(player.aid, "audio")
    }
    private fun cycleSub() = trackSwitchNotification {
        player.cycleSub(); TrackData(player.sid, "sub")
    }

    private fun selectTrack(type: String, get: () -> Int, set: (Int) -> Unit) {
        val tracks = player.tracks.getValue(type)
        val selectedMpvId = get()
        val restore = pauseForDialog()

        lateinit var dialog: AlertDialog
        dialog = with(AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            val view = layoutInflater.inflate(R.layout.dialog_speed_grid, null)
            val grid = view.findViewById<GridLayout>(R.id.speedGrid)
            val title = view.findViewById<TextView>(R.id.speedTitle)
            title.text = if (type == "audio") "Audio Track" else "Subtitle Track"

            // "Open File..." button
            run {
                val btn = Button(context, null, androidx.appcompat.R.attr.buttonStyleSmall)
                btn.text = "Open File..."
                btn.isAllCaps = false
                btn.setBackgroundResource(R.drawable.pill_button)
                btn.setTextColor(0xFFFFFFFF.toInt())
                val params = GridLayout.LayoutParams()
                params.width = 0
                params.height = GridLayout.LayoutParams.WRAP_CONTENT
                params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                params.setMargins(8, 8, 8, 8)
                btn.layoutParams = params
                btn.setOnClickListener {
                    dialog.dismiss()
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        this.type = if (type == "audio") "audio/*" else "*/*"
                        addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    activityResultCallbacks[if (type == "audio") RCODE_EXTERNAL_AUDIO else RCODE_EXTERNAL_SUB] = { result, data ->
                        if (result == RESULT_OK) {
                            val uri = data?.data
                            if (uri != null) {
                                val path = uri.toString()
                                MPVLib.command(arrayOf(if (type == "audio") "audio-add" else "sub-add", path))
                            }
                        }
                        restore()
                    }
                    startActivityForResult(intent, if (type == "audio") RCODE_EXTERNAL_AUDIO else RCODE_EXTERNAL_SUB)
                }
                grid.addView(btn)
            }
            
            for (track in tracks) {
                val btn = Button(context, null, androidx.appcompat.R.attr.buttonStyleSmall)
                btn.text = track.name
                btn.isAllCaps = false
                
                val isSelected = track.mpvId == selectedMpvId
                btn.setBackgroundResource(if (isSelected) R.drawable.pill_button_selected else R.drawable.pill_button)
                btn.setTextColor(if (isSelected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                
                val params = GridLayout.LayoutParams()
                params.width = 0
                params.height = GridLayout.LayoutParams.WRAP_CONTENT
                params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                params.setMargins(8, 8, 8, 8)
                btn.layoutParams = params

                btn.setOnClickListener {
                    set(track.mpvId)
                    restore()
                    trackSwitchNotification { TrackData(track.mpvId, type) }
                    dialog.dismiss()
                }
                grid.addView(btn)
            }

            setView(view)
            setOnDismissListener { restore() }
            create()
        }

        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.findViewById<View>(R.id.dismissBtn)?.setOnClickListener { dialog.dismiss() }
    }

    private fun pickAudio() = selectTrack("audio", { player.aid }, { player.aid = it })

    private fun pickSub() = selectTrack("sub", { player.sid }, { player.sid = it })

    private fun pickTracks() {
        val restore = pauseForDialog()
        lateinit var dialog: AlertDialog

        fun addSectionHeader(container: LinearLayout, title: String) {
            val tv = TextView(this).apply {
                text = title
                setTextColor(0xFFAAAAAA.toInt())
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(4, 20, 4, 8)
            }
            container.addView(tv)
        }

        fun addTrackPill(
            container: LinearLayout,
            label: String,
            isSelected: Boolean,
            onClick: () -> Unit
        ) {
            val btn = Button(this, null, androidx.appcompat.R.attr.buttonStyleSmall).apply {
                text = label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(32, 20, 32, 20)
                setBackgroundResource(if (isSelected) R.drawable.pill_button_selected else R.drawable.pill_button)
                setTextColor(if (isSelected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 6, 0, 6)
                layoutParams = lp
                setOnClickListener { onClick() }
            }
            container.addView(btn)
        }

        fun openExternalTrack(type: String) {
            dialog.dismiss()
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                this.type = if (type == "audio") "audio/*" else "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            val code = if (type == "audio") RCODE_EXTERNAL_AUDIO else RCODE_EXTERNAL_SUB
            activityResultCallbacks[code] = { result, data ->
                if (result == RESULT_OK) {
                    val uri = data?.data
                    if (uri != null) {
                        MPVLib.command(arrayOf(if (type == "audio") "audio-add" else "sub-add", uri.toString()))
                    }
                }
                restore()
            }
            startActivityForResult(intent, code)
        }

        val view = layoutInflater.inflate(R.layout.dialog_speed_grid, null)
        val grid = view.findViewById<GridLayout>(R.id.speedGrid)
        val title = view.findViewById<TextView>(R.id.speedTitle)
        title.text = "Tracks"

        val parentLayout = grid.parent as LinearLayout
        val gridIndex = parentLayout.indexOfChild(grid)
        parentLayout.removeView(grid)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        parentLayout.addView(listContainer, gridIndex)

        // Audio section
        addSectionHeader(listContainer, "AUDIO TRACKS")
        val audioTracks = player.tracks.getValue("audio")
        val currentAid = player.aid
        for (track in audioTracks) {
            addTrackPill(listContainer, track.name, track.mpvId == currentAid) {
                player.aid = track.mpvId
                trackSwitchNotification { TrackData(track.mpvId, "audio") }
                dialog.dismiss()
            }
        }
        addTrackPill(listContainer, "Open Audio File...", false) {
            openExternalTrack("audio")
        }

        // Subtitles section
        addSectionHeader(listContainer, "SUBTITLES")
        val subTracks = player.tracks.getValue("sub")
        val currentSid = player.sid
        for (track in subTracks) {
            addTrackPill(listContainer, track.name, track.mpvId == currentSid) {
                player.sid = track.mpvId
                trackSwitchNotification { TrackData(track.mpvId, "sub") }
                dialog.dismiss()
            }
        }
        addTrackPill(listContainer, "Open Subtitle File...", false) {
            openExternalTrack("sub")
        }

        dialog = with(AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            setView(view)
            setOnDismissListener { restore() }
            create()
        }
        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        val maxHeight = (resources.displayMetrics.heightPixels * 0.78).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        if (view is ScrollView) {
            view.post {
                if (view.height > maxHeight) {
                    dialog.window?.setLayout(width, maxHeight)
                }
            }
        }
        dialog.findViewById<View>(R.id.dismissBtn)?.setOnClickListener { dialog.dismiss() }
    }

    private fun openPlaylistMenu(restore: StateRestoreCallback) {
        val impl = PlaylistDialog(player)
        lateinit var dialog: AlertDialog

        impl.listeners = object : PlaylistDialog.Listeners {
            override fun pickFile() {}

            override fun openUrl() {
                val helper = Utils.OpenUrlDialog(this@MPVActivity)
                with (helper) {
                    builder.setPositiveButton(R.string.dialog_ok) { _, _ ->
                        MPVLib.command(arrayOf("loadfile", helper.text, "append"))
                        impl.refresh()
                    }
                    builder.setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
                    create().show()
                }
            }

            override fun onItemPicked(item: MPVView.PlaylistItem) {
                MPVLib.setPropertyInt("playlist-pos", item.index)
                dialog.dismiss()
            }
        }

        dialog = with (AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            val inflater = LayoutInflater.from(context)
            setView(impl.buildView(inflater))
            setOnDismissListener { restore() }
            create()
        }
        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun pickDecoder() {
        val restore = pauseForDialog()

        val items = mutableListOf(
            Pair("HW+", "mediacodec"),
            Pair("HW", "mediacodec-copy"),
            Pair("SW", "no")
        )
        val hwdecActive = player.hwdecActive

        lateinit var dialog: AlertDialog
        dialog = with(AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            val view = layoutInflater.inflate(R.layout.dialog_speed_grid, null)
            val grid = view.findViewById<GridLayout>(R.id.speedGrid)
            val title = view.findViewById<TextView>(R.id.speedTitle)
            title.text = "Decoder"
            
            for (item in items) {
                val btn = Button(context, null, androidx.appcompat.R.attr.buttonStyleSmall)
                btn.text = item.first
                btn.isAllCaps = false
                
                val isSelected = item.second == hwdecActive
                btn.setBackgroundResource(if (isSelected) R.drawable.pill_button_selected else R.drawable.pill_button)
                btn.setTextColor(if (isSelected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                
                val params = GridLayout.LayoutParams()
                params.width = 0
                params.height = GridLayout.LayoutParams.WRAP_CONTENT
                params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                params.setMargins(8, 8, 8, 8)
                btn.layoutParams = params

                btn.setOnClickListener {
                    MPVLib.setPropertyString("hwdec", item.second)
                    updateDecoderButton()
                    dialog.dismiss()
                }
                grid.addView(btn)
            }

            setView(view)
            setOnDismissListener { restore() }
            create()
        }

        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.findViewById<View>(R.id.dismissBtn)?.setOnClickListener { dialog.dismiss() }
    }

    private fun cycleSpeed() {
        player.cycleSpeed()
    }

    private fun toggleMute() {
        val muted = MPVLib.getPropertyBoolean("mute") ?: false
        MPVLib.setPropertyBoolean("mute", !muted)
        updateMuteButton(!muted)
    }

    private fun updateMuteButton(muted: Boolean) {
        val icon = if (muted) R.drawable.ic_volume_off_white_24dp else R.drawable.ic_volume_up_white_24dp
        binding.muteBtn.setImageResource(icon)
        binding.muteBtn.alpha = if (muted) 0.5f else 1.0f
    }

    private fun openVideoSettings() {
        val restore = pauseForDialog()
        val impl = VideoSettingsDialog(player)
        val dialog = with (AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            val view = impl.buildView(layoutInflater)
            setView(view)
            setOnDismissListener { restore() }
            create()
        }
        dialog.show()
        
        // Limit width to 70% of screen
        val width = (resources.displayMetrics.widthPixels * 0.70).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        
        dialog.findViewById<View>(R.id.doneBtn)?.setOnClickListener { dialog.dismiss() }
        dialog.findViewById<View>(R.id.settingsBtn)?.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(this, PreferenceActivity::class.java))
        }
        dialog.findViewById<View>(R.id.advancedBtn)?.setOnClickListener {
            dialog.dismiss()
            openAdvancedMenu(restore)
        }
    }

    private fun openMediaInfo() {
        val restore = pauseForDialog()
        val view = layoutInflater.inflate(R.layout.dialog_media_info, null)
        val container = view.findViewById<LinearLayout>(R.id.mediaInfoContainer)

        fun addSection(title: String, rows: List<Pair<String, String>>) {
            if (rows.isEmpty()) return
            val header = TextView(this).apply {
                text = title
                setTextColor(0xFF33B5E5.toInt())
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, if (container.childCount > 0) dp(12) else 0, 0, dp(4))
            }
            container.addView(header)
            for ((label, value) in rows) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val labelView = TextView(this).apply {
                    text = label
                    setTextColor(0xFFAAAAAA.toInt())
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(dp(118), LinearLayout.LayoutParams.WRAP_CONTENT)
                }
                val valueView = TextView(this).apply {
                    text = value
                    setTextColor(0xFFFFFFFF.toInt())
                    textSize = 13f
                    setTextIsSelectable(true)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(labelView)
                row.addView(valueView)
                container.addView(row)
            }
        }

        val fileRows = mutableListOf<Pair<String, String>>()
        val title = MPVLib.getPropertyString("media-title")?.takeIf { it.isNotBlank() }
        val filename = MPVLib.getPropertyString("filename")?.takeIf { it.isNotBlank() }
        if (title != null) fileRows += "Title" to title
        if (filename != null && filename != title) fileRows += "Filename" to filename
        MPVLib.getPropertyString("file-format")?.takeIf { it.isNotBlank() }?.let {
            fileRows += "Container" to it
        }
        MPVLib.getPropertyDouble("file-size")?.takeIf { it > 0.0 }?.let {
            fileRows += "File Size" to formatBytes(it)
        }
        val dur = MPVLib.getPropertyDouble("duration/full") ?: MPVLib.getPropertyDouble("duration")
        if (dur != null && dur > 0.0) {
            fileRows += "Duration" to Utils.prettyTime(dur.roundToInt())
        }
        addSection("File", fileRows)

        val videoRows = mutableListOf<Pair<String, String>>()
        val vw = MPVLib.getPropertyInt("video-params/w")
        val vh = MPVLib.getPropertyInt("video-params/h")
        val dw = MPVLib.getPropertyInt("dwidth")
        val dh = MPVLib.getPropertyInt("dheight")
        if (vw != null && vh != null && vw > 0 && vh > 0) {
            val resText = if (dw != null && dh != null && dw > 0 && dh > 0 && (dw != vw || dh != vh)) {
                "${vw}×${vh} (display ${dw}×${dh})"
            } else {
                "${vw}×${vh}"
            }
            videoRows += "Resolution" to resText
        }
        val containerFps = MPVLib.getPropertyDouble("container-fps")?.takeIf { it > 0.0 }
        val actualFps = MPVLib.getPropertyDouble("estimated-vf-fps")?.takeIf { it > 0.0 }
        if (containerFps != null || actualFps != null) {
            val fpsText = buildString {
                if (containerFps != null) append(String.format(Locale.US, "%.3f fps", containerFps).replace(".000", ""))
                if (actualFps != null && (containerFps == null || kotlin.math.abs(actualFps - containerFps) > 0.5)) {
                    if (isNotEmpty()) append(" ")
                    append(String.format(Locale.US, "(out %.2f fps)", actualFps))
                }
            }
            videoRows += "Frame Rate" to fpsText
        }
        MPVLib.getPropertyString("video-codec")?.takeIf { it.isNotBlank() }?.let {
            videoRows += "Codec" to it
        }
        val hwdecCurrent = MPVLib.getPropertyString("hwdec-current")?.takeIf { it.isNotBlank() }
        if (hwdecCurrent != null) {
            videoRows += "Decoder" to if (hwdecCurrent == "no") "Software (SW)" else "Hardware ($hwdecCurrent)"
        }
        MPVLib.getPropertyDouble("video-bitrate")?.takeIf { it > 0.0 }?.let {
            videoRows += "Bitrate" to formatBitrate(it)
        }
        val pixFmt = MPVLib.getPropertyString("video-params/pixelformat")?.takeIf { it.isNotBlank() }
        val hwPixFmt = MPVLib.getPropertyString("video-params/hw-pixelformat")?.takeIf { it.isNotBlank() }
        if (pixFmt != null) {
            videoRows += "Pixel Format" to if (hwPixFmt != null) "$pixFmt ($hwPixFmt)" else pixFmt
        }
        val colorParts = listOfNotNull(
            MPVLib.getPropertyString("video-params/primaries")?.takeIf { it.isNotBlank() },
            MPVLib.getPropertyString("video-params/gamma")?.takeIf { it.isNotBlank() },
            MPVLib.getPropertyString("video-params/colormatrix")?.takeIf { it.isNotBlank() },
            MPVLib.getPropertyString("video-params/colorlevels")?.takeIf { it.isNotBlank() }
        )
        if (colorParts.isNotEmpty()) {
            videoRows += "Color" to colorParts.joinToString(" / ")
        }
        val sigPeak = MPVLib.getPropertyDouble("video-params/sig-peak")?.takeIf { it > 1.01 }
        val maxCll = MPVLib.getPropertyInt("video-params/max-cll")?.takeIf { it > 0 }
        val maxFall = MPVLib.getPropertyInt("video-params/max-fall")?.takeIf { it > 0 }
        if (sigPeak != null || maxCll != null) {
            val hdrParts = mutableListOf<String>()
            if (sigPeak != null) hdrParts += String.format(Locale.US, "Peak %.0f nits", sigPeak * 203.0)
            if (maxCll != null) hdrParts += "MaxCLL ${maxCll}"
            if (maxFall != null) hdrParts += "MaxFALL ${maxFall}"
            videoRows += "HDR" to hdrParts.joinToString(", ")
        }
        MPVLib.getPropertyInt("video-params/rotate")?.takeIf { it != 0 }?.let {
            videoRows += "Rotation" to "${it}°"
        }
        addSection("Video", videoRows)

        val audioRows = mutableListOf<Pair<String, String>>()
        MPVLib.getPropertyString("audio-codec")?.takeIf { it.isNotBlank() }?.let {
            audioRows += "Codec" to it
        }
        val channels = MPVLib.getPropertyString("audio-params/channels")?.takeIf { it.isNotBlank() }
            ?: MPVLib.getPropertyInt("audio-params/channel-count")?.let { "${it}ch" }
        val sampleRate = MPVLib.getPropertyInt("audio-params/samplerate")?.takeIf { it > 0 }
        if (channels != null || sampleRate != null) {
            val audioFmt = listOfNotNull(
                channels,
                sampleRate?.let { String.format(Locale.US, "%.1f kHz", it / 1000.0) }
            ).joinToString(" @ ")
            audioRows += "Format" to audioFmt
        }
        MPVLib.getPropertyDouble("audio-bitrate")?.takeIf { it > 0.0 }?.let {
            audioRows += "Bitrate" to formatBitrate(it)
        }
        addSection("Audio", audioRows)

        val playRows = mutableListOf<Pair<String, String>>()
        val pos = MPVLib.getPropertyDouble("time-pos/full") ?: MPVLib.getPropertyDouble("time-pos")
        if (pos != null && dur != null && dur > 0.0) {
            playRows += "Position" to "${Utils.prettyTime(pos.roundToInt())} / ${Utils.prettyTime(dur.roundToInt())}"
        }
        val speed = player.playbackSpeed ?: 1.0
        playRows += "Speed" to String.format(Locale.US, "%.2fx", speed).replace(".00x", "x")
        val cacheDur = MPVLib.getPropertyDouble("demuxer-cache-duration")?.takeIf { it >= 0.0 }
        val cacheBytes = MPVLib.getPropertyString("demuxer-cache-state/fw-bytes")?.toDoubleOrNull()?.takeIf { it > 0.0 }
        if (cacheDur != null || cacheBytes != null) {
            val cStr = buildString {
                if (cacheDur != null) append(String.format(Locale.US, "%.1fs", cacheDur))
                if (cacheBytes != null) {
                    if (isNotEmpty()) append(" ")
                    append("(${formatBytes(cacheBytes)})")
                }
            }
            playRows += "Cache" to cStr
        }
        val dropped = MPVLib.getPropertyInt("frame-drop-count") ?: 0
        val decDropped = MPVLib.getPropertyInt("decoder-frame-drop-count") ?: 0
        if (dropped > 0 || decDropped > 0) {
            playRows += "Dropped" to "$dropped VO / $decDropped decoder"
        }
        addSection("Playback", playRows)

        val dialog = with(AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            setView(view)
            setOnDismissListener { restore() }
            create()
        }
        dialog.show()
        val width = (resources.displayMetrics.widthPixels * 0.72).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.findViewById<View>(R.id.dismissBtn)?.setOnClickListener { dialog.dismiss() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun formatBytes(bytes: Double): String {
        return when {
            bytes >= 1024.0 * 1024.0 * 1024.0 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024.0 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.0f B", bytes)
        }
    }

    private fun formatBitrate(bps: Double): String {
        return when {
            bps >= 1_000_000.0 -> String.format(Locale.US, "%.2f Mbps", bps / 1_000_000.0)
            bps >= 1_000.0 -> String.format(Locale.US, "%.0f kbps", bps / 1_000.0)
            else -> String.format(Locale.US, "%.0f bps", bps)
        }
    }

    private fun pickSpeed() {
        val restore = pauseForDialog()
        val speeds = arrayOf(0.01, 0.05, 0.1, 0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 4.0, 8.0)
        val currentSpeed = player.playbackSpeed ?: 1.0

        lateinit var dialog: AlertDialog
        dialog = with(AlertDialog.Builder(this, R.style.ModernOverlayDialog)) {
            val view = layoutInflater.inflate(R.layout.dialog_speed_grid, null)
            val grid = view.findViewById<GridLayout>(R.id.speedGrid)
            
            for (speed in speeds) {
                val btn = Button(context, null, androidx.appcompat.R.attr.buttonStyleSmall)
                btn.text = "${speed}x"
                btn.isAllCaps = false
                
                // Style as pill
                val isSelected = kotlin.math.abs(speed - currentSpeed) < 0.001
                btn.setBackgroundResource(if (isSelected) R.drawable.pill_button_selected else R.drawable.pill_button)
                btn.setTextColor(if (isSelected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                
                // Set layout params for 3-column grid with margins
                val params = GridLayout.LayoutParams()
                params.width = 0
                params.height = GridLayout.LayoutParams.WRAP_CONTENT
                params.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                params.setMargins(8, 8, 8, 8)
                btn.layoutParams = params

                btn.setOnClickListener {
                    player.playbackSpeed = speed
                    restore()
                    updateSpeedButton()
                    dialog.dismiss()
                }
                grid.addView(btn)
            }

            setView(view)
            setOnDismissListener { restore() }
            create()
        }

        dialog.show()
        
        // Limit width to 85% of screen for better fit
        val width = (resources.displayMetrics.widthPixels * 0.85).toInt()
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)

        dialog.findViewById<View>(R.id.dismissBtn)?.setOnClickListener { dialog.dismiss() }
    }

    private fun goIntoPiP() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N)
            return
        updatePiPParams(true)
        enterPictureInPictureMode()
    }

    private fun lockUI() {
        lockedUI = true
        hideControlsFade()
    }

    private fun unlockUI() {
        binding.unlockBtn.visibility = View.GONE
        lockedUI = false
        showControls()
    }

    data class MenuItem(@IdRes val idRes: Int, val handler: () -> Boolean)
    private fun genericMenu(
            @LayoutRes layoutRes: Int, buttons: List<MenuItem>, hiddenButtons: Set<Int>,
            restoreState: StateRestoreCallback) {
        lateinit var dialog: AlertDialog

        val builder = AlertDialog.Builder(this)
        val dialogView = LayoutInflater.from(builder.context).inflate(layoutRes, null)

        for (button in buttons) {
            val buttonView = dialogView.findViewById<Button>(button.idRes)
            buttonView.setOnClickListener {
                val ret = button.handler()
                if (ret) // restore state immediately
                    restoreState()
                dialog.dismiss()
            }
        }

        hiddenButtons.forEach { dialogView.findViewById<View>(it).isVisible = false }

        if (Utils.visibleChildren(dialogView) == 0) {
            Log.w(TAG, "Not showing menu because it would be empty")
            restoreState()
            return
        }

        Utils.handleInsetsAsPadding(dialogView)

        with (builder) {
            setView(dialogView)
            setOnCancelListener { restoreState() }
            dialog = create()
        }
        dialog.show()
    }

    private fun openTopMenu() {
        val restoreState = pauseForDialog()

        fun addExternalThing(cmd: String, result: Int, data: Intent?) {
            if (result != RESULT_OK)
                return
            // file picker may return a content URI or a bare file path
            val path = data!!.getStringExtra("path")!!
            val path2 = if (path.startsWith("content://"))
                translateContentUri(Uri.parse(path))
            else
                path
            MPVLib.command(arrayOf(cmd, path2, "cached"))
        }

        /******/
        val hiddenButtons = mutableSetOf<Int>()
        val buttons: MutableList<MenuItem> = mutableListOf(
                MenuItem(R.id.playlistBtn) {
                    openPlaylistMenu(restoreState); false
                },
                MenuItem(R.id.backgroundBtn) {
                    // restoring state may (un)pause so do that first
                    restoreState()
                    backgroundPlayMode = "always"
                    player.paused = false
                    moveTaskToBack(true)
                    false
                },
                MenuItem(R.id.chapterBtn) {
                    val chapters = player.loadChapters()
                    if (chapters.isEmpty())
                        return@MenuItem true
                    val chapterArray = chapters.map {
                        val timecode = Utils.prettyTime(it.time.roundToInt())
                        if (!it.title.isNullOrEmpty())
                            getString(R.string.ui_chapter, it.title, timecode)
                        else
                            getString(R.string.ui_chapter_fallback, it.index+1, timecode)
                    }.toTypedArray()
                    val selectedIndex = MPVLib.getPropertyInt("chapter") ?: 0
                    with (AlertDialog.Builder(this)) {
                        setSingleChoiceItems(chapterArray, selectedIndex) { dialog, item ->
                            MPVLib.setPropertyInt("chapter", chapters[item].index)
                            dialog.dismiss()
                        }
                        setOnDismissListener { restoreState() }
                        create().show()
                    }; false
                },
                MenuItem(R.id.chapterPrev) {
                    MPVLib.command(arrayOf("add", "chapter", "-1")); true
                },
                MenuItem(R.id.chapterNext) {
                    MPVLib.command(arrayOf("add", "chapter", "1")); true
                },
                MenuItem(R.id.advancedBtn) { openAdvancedMenu(restoreState); false },
                MenuItem(R.id.orientationBtn) {
                    autoRotationMode = "manual"
                    cycleOrientation()
                    true
                }
        )

        if (!isPlayingAudio)
            hiddenButtons.add(R.id.backgroundBtn)
        if ((MPVLib.getPropertyInt("chapter-list/count") ?: 0) == 0)
            hiddenButtons.add(R.id.rowChapter)
        /******/

        genericMenu(R.layout.dialog_top_menu, buttons, hiddenButtons, restoreState)
    }

    private fun genericPickerDialog(
        picker: PickerDialog, @StringRes titleRes: Int, property: String,
        restoreState: StateRestoreCallback
    ) {
        val dialog = with(AlertDialog.Builder(this)) {
            setTitle(titleRes)
            val inflater = LayoutInflater.from(context)
            setView(picker.buildView(inflater))
            setPositiveButton(R.string.dialog_ok) { _, _ ->
                picker.number?.let {
                    if (picker.isInteger())
                        MPVLib.setPropertyInt(property, it.toInt())
                    else
                        MPVLib.setPropertyDouble(property, it)
                }
            }
            setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
            setOnDismissListener { restoreState() }
            create()
        }

        picker.number = MPVLib.getPropertyDouble(property)
        dialog.show()
    }

    private fun openAdvancedMenu(restoreState: StateRestoreCallback) {
        /******/
        val hiddenButtons = mutableSetOf<Int>()
        val buttons: MutableList<MenuItem> = mutableListOf(
                MenuItem(R.id.subSeekPrev) {
                    MPVLib.command(arrayOf("sub-seek", "-1")); true
                },
                MenuItem(R.id.subSeekNext) {
                    MPVLib.command(arrayOf("sub-seek", "1")); true
                },
                MenuItem(R.id.statsBtn) {
                    MPVLib.command(arrayOf("script-binding", "stats/display-stats-toggle")); true
                },
                MenuItem(R.id.aspectBtn) {
                    val ratios = resources.getStringArray(R.array.aspect_ratios)
                    with (AlertDialog.Builder(this)) {
                        setItems(R.array.aspect_ratio_names) { dialog, item ->
                            if (ratios[item] == "panscan") {
                                MPVLib.setPropertyString("video-aspect-override", "-1")
                                MPVLib.setPropertyDouble("panscan", 1.0)
                            } else {
                                MPVLib.setPropertyString("video-aspect-override", ratios[item])
                                MPVLib.setPropertyDouble("panscan", 0.0)
                            }
                            dialog.dismiss()
                        }
                        setOnDismissListener { restoreState() }
                        create().show()
                    }; false
                },
        )

        val statsButtons = arrayOf(R.id.statsBtn1, R.id.statsBtn2, R.id.statsBtn3)
        for (i in 1..3) {
            buttons.add(MenuItem(statsButtons[i-1]) {
                MPVLib.command(arrayOf("script-binding", "stats/display-page-$i")); true
            })
        }

        // contrast, brightness and others get a -100 to 100 slider
        val basicIds = arrayOf(R.id.contrastBtn, R.id.brightnessBtn, R.id.gammaBtn, R.id.saturationBtn)
        val basicProps = arrayOf("contrast", "brightness", "gamma", "saturation")
        val basicTitles = arrayOf(R.string.contrast, R.string.video_brightness, R.string.gamma, R.string.saturation)
        basicIds.forEachIndexed { index, id ->
            buttons.add(MenuItem(id) {
                val slider = SliderPickerDialog(-100.0, 100.0, 1, R.string.format_fixed_number)
                genericPickerDialog(slider, basicTitles[index], basicProps[index], restoreState)
                false
            })
        }

        // audio / sub delay get a decimal picker
        buttons.add(MenuItem(R.id.audioDelayBtn) {
            val picker = DecimalPickerDialog(-600.0, 600.0)
            genericPickerDialog(picker, R.string.audio_delay, "audio-delay", restoreState)
            false
        })
        buttons.add(MenuItem(R.id.subDelayBtn) {
            val picker = SubDelayDialog(-600.0, 600.0)
            val dialog = with(AlertDialog.Builder(this)) {
                setTitle(R.string.sub_delay)
                val inflater = LayoutInflater.from(context)
                setView(picker.buildView(inflater))
                setPositiveButton(R.string.dialog_ok) { _, _ ->
                    picker.delay1?.let { player.subDelay = it }
                    picker.delay2?.let { player.secondarySubDelay = it }
                }
                setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
                setOnDismissListener { restoreState() }
                create()
            }

            picker.delay1 = player.subDelay ?: 0.0
            picker.delay2 = if (player.secondarySid != -1) player.secondarySubDelay else null
            dialog.show()
            false
        })

        if (player.vid == -1)
            hiddenButtons.addAll(arrayOf(R.id.rowVideo1, R.id.rowVideo2, R.id.aspectBtn))
        if (player.aid == -1 || player.vid == -1)
            hiddenButtons.add(R.id.audioDelayBtn)
        if (player.sid == -1 && player.secondarySid == -1)
            hiddenButtons.addAll(arrayOf(R.id.subDelayBtn, R.id.rowSubSeek))
        /******/

        genericMenu(R.layout.dialog_advanced_menu, buttons, hiddenButtons, restoreState)
    }

    private fun cycleOrientation() {
        autoRotationMode = "manual"
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        requestedOrientation = if (isLandscape)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private var activityResultCallbacks: MutableMap<Int, ActivityResultCallback> = mutableMapOf()

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        activityResultCallbacks.remove(requestCode)?.invoke(resultCode, data)
    }

    private fun refreshUi() {
        // forces update of entire UI, used when resuming the activity
        updatePlaybackStatus(psc.pause)
        updatePlaybackPos(psc.positionSec)
        updatePlaybackDuration(psc.durationSec)
        updateAudioUI()
        updateOrientation()
        updateMetadataDisplay()
        updateDecoderButton()
        updateSpeedButton()
        updatePlaylistButtons()
        player.loadTracks()
    }

    private fun updateAudioUI() {
        val audioButtons = arrayOf(R.id.rewindBtn, R.id.playBtn, R.id.forwardBtn)
        val videoButtons = arrayOf(R.id.rewindBtn, R.id.playBtn, R.id.forwardBtn)

        val shouldUseAudioUI = isPlayingAudioOnly()
        if (shouldUseAudioUI == useAudioUI)
            return
        useAudioUI = shouldUseAudioUI
        Log.v(TAG, "Audio UI: $useAudioUI")

        val buttonGroup = binding.controlsButtonGroup

        if (useAudioUI) {
            // Change button layout of buttons group
            Utils.viewGroupReorder(buttonGroup, audioButtons)

            // Show song title and more metadata
            binding.controlsTitleGroup.visibility = View.VISIBLE
            Utils.viewGroupReorder(binding.controlsTitleGroup, arrayOf(R.id.titleTextView, R.id.minorTitleTextView))
            updateMetadataDisplay()

            showControls()
        } else {
            Utils.viewGroupReorder(buttonGroup, videoButtons)

            // Show title only depending on settings
            if (showMediaTitle) {
                binding.controlsTitleGroup.visibility = View.VISIBLE
                Utils.viewGroupReorder(binding.controlsTitleGroup, arrayOf(R.id.fullTitleTextView))
                updateMetadataDisplay()
            } else {
                binding.controlsTitleGroup.visibility = View.GONE
            }

            hideControls() // do NOT use fade runnable
        }
    }

    private fun updateScreenBrightness() {
        if (lastScreenBrightness == -1)
            return
        val lp = window.attributes
        lp.screenBrightness = lastScreenBrightness / 100f
        window.attributes = lp
    }

    private fun updateMetadataDisplay() {
        if (!useAudioUI) {
            if (showMediaTitle)
                binding.fullTitleTextView.text = psc.meta.formatTitle()
        } else {
            binding.titleTextView.text = psc.meta.formatTitle()
            binding.minorTitleTextView.text = psc.meta.formatArtistAlbum()
        }
    }

    private fun updatePlaybackPos(position: Int) {
        binding.playbackPositionTxt.text = Utils.prettyTime(position)
        if (useTimeRemaining) {
            val diff = psc.durationSec - position
            binding.playbackDurationTxt.text = if (diff <= 0)
                "-00:00"
            else
                Utils.prettyTime(-diff, true)
        }
        if (!userIsOperatingSeekbar)
            binding.playbackSeekbar.progress = position * SEEK_BAR_PRECISION

        // Note: do NOT add other update functions here just because this is called every second.
        // Use property observation instead.
        updateStats()
    }

    private fun updatePlaybackDuration(duration: Int) {
        if (!useTimeRemaining)
            binding.playbackDurationTxt.text = Utils.prettyTime(duration)
        if (!userIsOperatingSeekbar)
            binding.playbackSeekbar.max = duration * SEEK_BAR_PRECISION
    }

    private fun updatePlaybackStatus(paused: Boolean) {
        val r = if (paused) R.drawable.ic_play_arrow_black_24dp else R.drawable.ic_pause_black_24dp
        binding.playBtn.setImageResource(r)

        updatePiPParams()
        if (paused) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun updateDecoderButton() {
        binding.cycleDecoderBtn.text = when (player.hwdecActive) {
            "mediacodec" -> "HW+"
            "no" -> "SW"
            else -> "HW"
        }
    }

    private fun updateSpeedButton() {
        binding.cycleSpeedBtn.text = getString(R.string.ui_speed, psc.speed)
    }

    private fun updatePlaylistButtons() {
    }

    private fun updateOrientation(initial: Boolean = false) {
        // screen orientation is fixed (Android TV)
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_SCREEN_PORTRAIT))
            return

        if (autoRotationMode != "auto") {
            if (!initial)
                return // don't reset at runtime
            requestedOrientation = when (autoRotationMode) {
                "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            return
        }
        if (initial || player.vid == -1)
            return

        val ratio = player.getVideoAspect()?.toFloat() ?: 0f
        if (ratio == 0f || ratio in (1f / ASPECT_RATIO_MIN) .. ASPECT_RATIO_MIN) {
            // video is square, let Android do what it wants
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            return
        }
        requestedOrientation = if (ratio > 1f)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }

    @RequiresApi(26)
    private fun makeRemoteAction(@DrawableRes icon: Int, @StringRes title: Int, intentAction: String): RemoteAction {
        val intent = NotificationButtonReceiver.createIntent(this, intentAction)
        return RemoteAction(Icon.createWithResource(this, icon), getString(title), "", intent)
    }

    /**
     * Update Picture-in-picture parameters. Will only run if in PiP mode unless
     * `force` is set.
     */
    private fun updatePiPParams(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return
        if (!isInPictureInPictureMode && !force)
            return

        val playPauseAction = if (psc.pause)
            makeRemoteAction(R.drawable.ic_play_arrow_black_24dp, R.string.btn_play, "PLAY_PAUSE")
        else
            makeRemoteAction(R.drawable.ic_pause_black_24dp, R.string.btn_pause, "PLAY_PAUSE")
        val actions = mutableListOf<RemoteAction>()
        if (psc.playlistCount > 1) {
            actions.add(makeRemoteAction(
                R.drawable.ic_skip_previous_black_24dp, R.string.dialog_prev, "ACTION_PREV"
            ))
            actions.add(playPauseAction)
            actions.add(makeRemoteAction(
                R.drawable.ic_skip_next_black_24dp, R.string.dialog_next, "ACTION_NEXT"
            ))
        } else {
            actions.add(playPauseAction)
        }

        val params = with(PictureInPictureParams.Builder()) {
            val aspect = player.getVideoAspect() ?: 0.0
            setAspectRatio(Rational(aspect.times(10000).toInt(), 10000))
            setActions(actions)
        }
        try {
            setPictureInPictureParams(params.build())
        } catch (e: IllegalArgumentException) {
            // Android has some limits of what the aspect ratio can be
            params.setAspectRatio(Rational(1, 1))
            setPictureInPictureParams(params.build())
        }
    }

    // Media Session handling

    private val mediaSessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPause() {
            player.paused = true
        }
        override fun onPlay() {
            player.paused = false
        }
        override fun onSeekTo(pos: Long) {
            player.timePos = (pos / 1000.0)
        }
        override fun onSkipToNext() = playlistNext()
        override fun onSkipToPrevious() = playlistPrev()
        override fun onSetRepeatMode(repeatMode: Int) {
            MPVLib.setPropertyString("loop-playlist",
                if (repeatMode == PlaybackStateCompat.REPEAT_MODE_ALL) "inf" else "no")
            MPVLib.setPropertyString("loop-file",
                if (repeatMode == PlaybackStateCompat.REPEAT_MODE_ONE) "inf" else "no")
        }
        override fun onSetShuffleMode(shuffleMode: Int) {
            player.changeShuffle(false, shuffleMode == PlaybackStateCompat.SHUFFLE_MODE_ALL)
        }
    }

    private fun initMediaSession(): MediaSessionCompat {
        /*
            https://developer.android.com/guide/topics/media-apps/working-with-a-media-session
            https://developer.android.com/guide/topics/media-apps/audio-app/mediasession-callbacks
            https://developer.android.com/reference/android/support/v4/media/session/MediaSessionCompat
         */
        val session = MediaSessionCompat(this, TAG)
        session.setFlags(0)
        session.setCallback(mediaSessionCallback)
        return session
    }

    private fun updateMediaSession() {
        synchronized (psc) {
            mediaSession?.let { psc.write(it) }
        }
    }

    // mpv events

    private fun eventPropertyUi(property: String, dummy: Any?, metaUpdated: Boolean) {
        if (!activityIsForeground) return
        when (property) {
            "track-list" -> player.loadTracks()
            "current-tracks/audio/selected", "current-tracks/video/image" -> updateAudioUI()
            "hwdec-current" -> updateDecoderButton()
        }
        if (metaUpdated)
            updateMetadataDisplay()
    }

    private fun eventPropertyUi(property: String, value: Boolean) {
        if (!activityIsForeground) return
        when (property) {
            "pause" -> updatePlaybackStatus(value)
            "paused-for-cache" -> updateLoadingIndicator()
            "mute" -> { // indirectly from updateAudioPresence()
                updateAudioUI()
            }
        }
    }

    private fun eventPropertyUi(property: String, value: Long) {
        if (!activityIsForeground) return
        when (property) {
            "time-pos" -> updatePlaybackPos(psc.positionSec)
            "playlist-pos", "playlist-count" -> updatePlaylistButtons()
        }
    }

    private fun eventPropertyUi(property: String, value: Double) {
        if (!activityIsForeground) return
        when (property) {
            "duration/full" -> updatePlaybackDuration(psc.durationSec)
            "video-params/aspect", "video-params/rotate" -> {
                updateOrientation()
                updatePiPParams()
            }
            "container-fps" -> {
                player.updateSurfaceFrameRate(value.toFloat())
            }
        }
    }

    private fun eventPropertyUi(property: String, value: String, metaUpdated: Boolean) {
        if (!activityIsForeground) return
        when (property) {
            "speed" -> updateSpeedButton()
        }
        if (metaUpdated)
            updateMetadataDisplay()
    }

    private fun updateLoadingIndicator() {
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        val show = !inPip && (isFileLoading || psc.cachePause) && binding.gestureTextView.visibility != View.VISIBLE
        binding.loadingProgressBar.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun eventUi(eventId: Int) {
        if (!activityIsForeground) return
        when (eventId) {
            MpvEvent.MPV_EVENT_START_FILE -> {
                isFileLoading = true
                updateLoadingIndicator()
            }
            MpvEvent.MPV_EVENT_FILE_LOADED -> {
                if (player.paused == true && player.vid == -1) {
                    isFileLoading = false
                    updateLoadingIndicator()
                }
            }
            MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                isFileLoading = false
                updateLoadingIndicator()
            }
            MpvEvent.MPV_EVENT_END_FILE -> {
                isFileLoading = false
                player.updateSurfaceFrameRate(0f)
                updateLoadingIndicator()
            }
        }
    }

    override fun eventProperty(property: String) {
        val metaUpdated = psc.update(property)
        if (metaUpdated)
            updateMediaSession()
        if (property == "loop-file" || property == "loop-playlist") {
            mediaSession?.setRepeatMode(when (player.getRepeat()) {
                2 -> PlaybackStateCompat.REPEAT_MODE_ONE
                1 -> PlaybackStateCompat.REPEAT_MODE_ALL
                else -> PlaybackStateCompat.REPEAT_MODE_NONE
            })
        } else if (property == "current-tracks/audio/selected") {
            updateAudioPresence()
        }

        if (property == "pause" || property == "current-tracks/audio/selected")
            handleAudioFocus()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, null, metaUpdated) }
    }

    override fun eventProperty(property: String, value: Boolean) {
        val metaUpdated = psc.update(property, value)
        if (metaUpdated)
            updateMediaSession()
        if (property == "shuffle") {
            mediaSession?.setShuffleMode(if (value)
                PlaybackStateCompat.SHUFFLE_MODE_ALL
            else
                PlaybackStateCompat.SHUFFLE_MODE_NONE)
        } else if (property == "mute") {
            updateAudioPresence()
        }

        if (metaUpdated || property == "mute")
            handleAudioFocus()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value) }
    }

    override fun eventProperty(property: String, value: Long) {
        if (psc.update(property, value))
            updateMediaSession()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value) }
    }

    override fun eventProperty(property: String, value: Double) {
        if (psc.update(property, value))
            updateMediaSession()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value) }
    }

    override fun eventProperty(property: String, value: String) {
        val metaUpdated = psc.update(property, value)
        if (metaUpdated)
            updateMediaSession()

        if (!activityIsForeground) return
        eventUiHandler.post { eventPropertyUi(property, value, metaUpdated) }
    }

    override fun event(eventId: Int) {
        if (eventId == MpvEvent.MPV_EVENT_END_FILE) {
            psc.eof()
            updateMediaSession()
        }

        if (eventId == MpvEvent.MPV_EVENT_SHUTDOWN)
            finishWithResult(if (playbackHasStarted) RESULT_OK else RESULT_CANCELED)

        if (eventId == MpvEvent.MPV_EVENT_START_FILE) {
            val cmds = onloadCommands.toTypedArray()
            onloadCommands.clear()
            for (c in cmds)
                MPVLib.command(c)
            if (this.statsLuaMode > 0 && !playbackHasStarted) {
                MPVLib.command(arrayOf("script-binding", "stats/display-page-${this.statsLuaMode}-toggle"))
            }

            // Reset zoom/pan on new file
            eventUiHandler.post { resetVideoTransform() }

            playbackHasStarted = true
        }

        if (!activityIsForeground) return
        eventUiHandler.post { eventUi(eventId) }
    }

    // Gesture handler

    private var initialSeek = 0f
    private var lastSeekPosExact = -1f
    private var lastSmoothSeekTimeMs = 0L
    private var initialBright = 0f
    private var initialVolume = 0
    private var maxVolume = 0
    /** 0 = initial, 1 = paused, 2 = was already paused */
    private var pausedForSeek = 0

    private fun fadeGestureText() {
        fadeHandler.removeCallbacks(fadeRunnable3)
        binding.gestureTextView.visibility = View.VISIBLE

        fadeHandler.postDelayed(fadeRunnable3, 500L)
    }

    override fun onPropertyChange(p: PropertyChange, diff: Float) {
        val gestureTextView = binding.gestureTextView
        when (p) {
            /* Drag gestures */
            PropertyChange.Init -> {
                mightWantToToggleControls = false

                initialSeek = (player.timePos ?: (psc.position / 1000.0)).toFloat()
                lastSeekPosExact = -1f
                lastSmoothSeekTimeMs = 0L
                initialBright = Utils.getScreenBrightness(this) ?: 0.5f
                with (audioManager!!) {
                    initialVolume = getStreamVolume(STREAM_TYPE)
                    maxVolume = if (isVolumeFixed)
                        0
                    else
                        getStreamMaxVolume(STREAM_TYPE)
                }
                if (!isPlayingAudio)
                    maxVolume = 0 // disallow volume gesture if no audio
                pausedForSeek = 0

                fadeHandler.removeCallbacks(fadeRunnable3)
                gestureTextView.visibility = View.VISIBLE
                gestureTextView.text = ""
                updateLoadingIndicator()
            }
            PropertyChange.Seek -> {
                // disable seeking when duration is unknown
                val duration = (psc.duration / 1000f)
                if (duration == 0f || initialSeek < 0)
                    return

                val maxPos = (duration - 0.1f).coerceAtLeast(0f)
                val newPosExact = (initialSeek + diff).coerceIn(0f, maxPos)
                lastSeekPosExact = newPosExact
                val newPos = newPosExact.roundToInt()
                val newDiff = (newPosExact - initialSeek).roundToInt()
                if (smoothSeekGesture) {
                    val nowMs = SystemClock.uptimeMillis()
                    if (nowMs - lastSmoothSeekTimeMs >= 300L) {
                        player.timePos = newPosExact.toDouble()
                        lastSmoothSeekTimeMs = SystemClock.uptimeMillis()
                    }
                } else {
                    // seek faster than assigning to timePos, then refine on Finalize
                    MPVLib.command(arrayOf("seek", "$newPosExact", "absolute+keyframes"))
                }
                // Note: don't call updatePlaybackPos() here because mpv will seek a timestamp
                // actually present in the file, and not the exact one we specified.

                val posText = Utils.prettyTime(newPos)
                val diffText = Utils.prettyTime(newDiff, true)
                gestureTextView.text = getString(R.string.ui_seek_distance, posText, diffText)
            }
            PropertyChange.Volume -> {
                if (maxVolume == 0)
                    return
                val newVolume = (initialVolume + (diff * maxVolume).toInt()).coerceIn(0, maxVolume)
                val newVolumePercent = 100 * newVolume / maxVolume
                audioManager!!.setStreamVolume(STREAM_TYPE, newVolume, 0)

                gestureTextView.text = getString(R.string.ui_volume, newVolumePercent)
            }
            PropertyChange.Bright -> {
                val newBrightPercent = ((initialBright + diff).coerceIn(0f, 1f) * 100).roundToInt()
                lastScreenBrightness = newBrightPercent
                updateScreenBrightness()

                gestureTextView.text = getString(R.string.ui_brightness, newBrightPercent)
            }
            PropertyChange.Finalize -> {
                if (lastSeekPosExact >= 0f) {
                    player.timePos = lastSeekPosExact.toDouble()
                    lastSeekPosExact = -1f
                }
                if (pausedForSeek == 1)
                    player.paused = false
                gestureTextView.visibility = View.GONE
                updateLoadingIndicator()
            }

            /* Tap gestures */
            PropertyChange.SeekFixed -> {
                val seekTime = diff * 10f
                val newPos = psc.positionSec + seekTime.toInt() // only for display
                MPVLib.command(arrayOf("seek", seekTime.toString(), "relative"))

                val diffText = Utils.prettyTime(seekTime.toInt(), true)
                gestureTextView.text = getString(R.string.ui_seek_distance, Utils.prettyTime(newPos), diffText)
                fadeGestureText()
            }
            PropertyChange.PlayPause -> onTapAt(diff)
            PropertyChange.DoubleSpeed -> {
                if (diff > 0.5f) {
                    if (!isDoubleSpeedActive) {
                        speedBeforeDoubleSpeed = player.playbackSpeed ?: 1.0
                        MPVLib.setPropertyDouble("speed", 2.0)
                        isDoubleSpeedActive = true
                        showTopPopup("2X Speed", isRight = true, isSpeed = true)
                    }
                } else {
                    if (isDoubleSpeedActive) {
                        MPVLib.setPropertyDouble("speed", speedBeforeDoubleSpeed)
                        isDoubleSpeedActive = false
                        hideTopPopup()
                    }
                }
            }
            PropertyChange.Custom -> {
                val keycode = 0x10002 + diff.toInt()
                MPVLib.command(arrayOf("keypress", "0x%x".format(keycode)))
            }
        }
    }

    companion object {
        private const val TAG = "mpv"
        // how long should controls be displayed on screen (ms)
        private const val CONTROLS_DISPLAY_TIMEOUT = 3000L
        // how long controls fade to disappear (ms)
        private const val CONTROLS_FADE_DURATION = 500L
        // smallest aspect ratio that is considered non-square
        private const val ASPECT_RATIO_MIN = 1.2f // covers 5:4 and up
        // fraction to which audio volume is ducked on loss of audio focus
        private const val AUDIO_FOCUS_DUCKING = 0.5f
        // request codes for invoking other activities
        private const val RCODE_EXTERNAL_AUDIO = 1000
        private const val RCODE_EXTERNAL_SUB = 1001
        private const val RCODE_LOAD_FILE = 1002
        // action of result intent
        private const val RESULT_INTENT = "is.xyz.mpv.MPVActivity.result"
        // stream type used with AudioManager
        private const val STREAM_TYPE = AudioManager.STREAM_MUSIC
        // precision used by seekbar (1/s)
        private const val SEEK_BAR_PRECISION = 2
        // View-level pinch/pan/zoom bounds
        private const val MIN_VIDEO_SCALE = 0.1f
        private const val MAX_VIDEO_SCALE = 10.0f
    }
}
