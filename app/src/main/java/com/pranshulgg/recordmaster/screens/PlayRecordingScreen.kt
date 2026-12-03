package com.pranshulgg.recordmaster.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.pranshulgg.recordmaster.helpers.PlaybackController
import com.pranshulgg.recordmaster.helpers.PreferencesHelper
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.navigation.NavController
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import com.pranshulgg.recordmaster.R
import com.pranshulgg.recordmaster.ui.components.DropdownMenu
import com.pranshulgg.recordmaster.ui.components.HapticOnPress
import com.pranshulgg.recordmaster.ui.components.Symbol
import com.pranshulgg.recordmaster.utils.WaveformCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PlayRecordingScreen(filePath: String, onDone: () -> Unit, navController: NavController) {
    val context = LocalContext.current
    val file = remember { File(filePath) }

    // Playback lives in PlaybackController (shared with the media notification), so it keeps
    // going, and stays controllable, when you switch to another app.
    val player = PlaybackController.player.collectAsState()
    val isPlaying by PlaybackController.isPlaying.collectAsState()
    var currentPos by remember { mutableStateOf(0) }
    var duration by remember { mutableStateOf(0) }
    val sdfDate = SimpleDateFormat("MMM dd", Locale.getDefault())
    val sdfTime = SimpleDateFormat("hh:mm a", Locale.getDefault())

    val date = sdfDate.format(Date(file.lastModified()))
    val time = sdfTime.format(Date(file.lastModified()))

    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    val maxVisibleBars = 120
    val requestedBarCount = WaveformCache.BAR_COUNT

    // Instant if this recording's waveform was already prepared (opened before or warmed up).
    val staticAmpsState = remember(filePath) { mutableStateOf(WaveformCache.peek(file)) }
    var isComputing by remember { mutableStateOf(false) }

    // Playback is prepared as soon as the screen opens, so Play starts instantly.
    LaunchedEffect(filePath) {
        PlaybackController.load(context, filePath)
        currentPos = PlaybackController.position()
        duration = PlaybackController.duration.value
    }

    val controllerDuration by PlaybackController.duration.collectAsState()
    LaunchedEffect(controllerDuration) { if (controllerDuration > 0) duration = controllerDuration }

    LaunchedEffect(Unit) {
        PlaybackController.completions.collect { currentPos = duration }
    }
    LaunchedEffect(Unit) {
        PlaybackController.errors.collect { snackbarHostState.showSnackbar(it) }
    }

    // First time playing, ask once to show the playback notification (playback works without it).
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    fun togglePlayback() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            PreferencesHelper.getBool("asked_notification_permission") != true
        ) {
            PreferencesHelper.setBool("asked_notification_permission", true)
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        PlaybackController.toggle()
    }

    // Duration first (cheap), so the time labels appear right away.
    LaunchedEffect(filePath) {
        try {
            withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toIntOrNull()
                } finally {
                    retriever.release()
                }
            }?.let { d -> if (duration == 0) duration = d }
        } catch (_: Exception) {
        }
    }

    LaunchedEffect(filePath) {
        if (staticAmpsState.value != null) return@LaunchedEffect
        isComputing = true
        try {
            staticAmpsState.value = WaveformCache.get(context, file)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            staticAmpsState.value = null
            coroutineScope.launch { snackbarHostState.showSnackbar("Waveform compute failed: ${e.message}") }
        } finally {
            isComputing = false
        }
    }

    // Also re-syncs when the notification seeks or pauses while this screen is open.
    val playbackVersion by PlaybackController.version.collectAsState()
    LaunchedEffect(isPlaying, player.value, playbackVersion) {
        currentPos = PlaybackController.position()
        while (isPlaying && player.value != null) {
            currentPos = PlaybackController.position()
            delay(50)
        }
    }

    // Leaving the screen stops playback; a rotation or the system recreating the activity doesn't.
    DisposableEffect(Unit) {
        onDispose {
            val activity = context as? android.app.Activity
            if (activity?.isChangingConfigurations != true &&
                activity?.isFinishing != true &&
                activity?.isDestroyed != true
            ) {
                PlaybackController.stop()
            }
        }
    }



    Scaffold(
        topBar = { TopAppBar(
            navigationIcon = {
                IconButton(
                    onClick = {onDone()}
                ) {
                    Symbol(R.drawable.arrow_back_24px, color = MaterialTheme.colorScheme.onSurface)
                }
            },
            title = { Text(file.nameWithoutExtension) },
            subtitle = {Text("$date at $time")},
            actions = {
                DropdownMenu(
                    navController,
                    onDelete = {
                        coroutineScope.launch {
                            try {
                                PlaybackController.stop()

                                val ok = file.delete()
                                if (ok) {
                                    onDone()
                                } else {
                                    snackbarHostState.showSnackbar("Delete failed")
                                }
                            } catch (e: Exception) {
                                snackbarHostState.showSnackbar("Delete error: ${e.message}")
                            }
                        }
                    },
                    onShare = {
                        try {
                            val uri: Uri = try {
                                FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                            } catch (_: Exception) {
                                Uri.fromFile(file)
                            }
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "audio/*"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            val chooser = Intent.createChooser(shareIntent, "Share audio")
                            context.startActivity(chooser)
                        } catch (e: Exception) {

                        }
                    },
                    file = file
                )
            }
        )
         },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        // Short, wide screens (a tablet or phone in landscape) don't have the height for the stacked
        // layout: the button row can't fit under the waveform and Compose throws. Put the controls
        // beside the waveform there instead.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
        ) {
            val compact = maxHeight < 520.dp && maxWidth > maxHeight


            val displayBarCount = min(staticAmpsState.value?.size ?: requestedBarCount, maxVisibleBars)

            var uiProgress by remember { mutableStateOf(0f) }
            var isUserSeeking by remember { mutableStateOf(false) }
            fun seekToMs(targetMs: Int) {
                val clamped = targetMs.coerceIn(0, duration)
                PlaybackController.seekTo(clamped)
                currentPos = clamped
                if (duration > 0) uiProgress = (clamped / duration.toFloat()).coerceIn(0f, 1f)
            }
            fun seekBy(deltaMs: Int) {
                seekToMs(currentPos + deltaMs)
            }


            val waveformPane: @Composable (Modifier) -> Unit = { paneModifier ->
                Box(
                    modifier = paneModifier
                        .clip(MaterialTheme.shapes.extraLarge)
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center
                ) {
                WaveformBars(
                    audioSessionId = if (staticAmpsState.value == null && !isComputing) player.value?.audioSessionId ?: 0 else 0,
                    progress = if (!isUserSeeking && duration > 0) currentPos / duration.toFloat() else uiProgress,
                    onSeek = { frac ->
                        val target = (frac * duration).toInt().coerceIn(0, duration)
                        PlaybackController.seekTo(target)
                        currentPos = target
                        uiProgress = frac.coerceIn(0f, 1f)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    barCount = displayBarCount,
                    staticAmps = staticAmpsState.value,
                    barWidth = 8.dp,
                    barSpacing = 5.dp,
                    isUserSeeking = isUserSeeking
                )

                if (isComputing && staticAmpsState.value == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 24.dp, vertical = 12.dp)
                    ) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            }

            val controlsPane: @Composable () -> Unit = {
            val interactionSource = remember { MutableInteractionSource() }
            Column(
                Modifier.padding(end = 5.dp, start = 5.dp)
            ) {

            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                val fracFromPlayer = if (duration > 0) currentPos / duration.toFloat() else 0f
                LaunchedEffect(fracFromPlayer, isUserSeeking) {
                    if (!isUserSeeking) uiProgress = fracFromPlayer.coerceIn(0f, 1f)
                }

                Slider(
                    value = uiProgress.coerceIn(0f, 1f),
                    onValueChange = { new ->
                        isUserSeeking = true
                        uiProgress = new.coerceIn(0f, 1f)
                    },
                    track = { sliderState ->
                        SliderDefaults.Track(
                            sliderState = sliderState,
                            modifier = Modifier.height(5.dp)
                        )
                    },
                    thumb = {
                        SliderDefaults.Thumb(
                            interactionSource,
                            modifier = Modifier.width(5.dp).height(18.dp)
                        )

                    },
                    onValueChangeFinished = {
                        isUserSeeking = false
                        val target = (uiProgress * duration).toInt().coerceIn(0, duration)
                        PlaybackController.seekTo(target)
                        currentPos = target
                    },
                    modifier = Modifier.fillMaxWidth().height(26.dp)
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    formatMs(if (isUserSeeking) (uiProgress * duration).toInt() else currentPos),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(formatMs(duration), color = MaterialTheme.colorScheme.onSurface)
            }
            }
            Spacer(modifier = Modifier.height(18.dp))

            val interactionSources = remember { List(3) { MutableInteractionSource() } }
            // Same physical-button click as the record button: -5s, play/pause, +10s
            interactionSources.forEach { HapticOnPress(it) }


            ButtonGroup(

                overflowIndicator = { menuState ->
                    FilledIconButton(
                        onClick = {}) {} }
            ) {

                customItem(
                    {
                        Button(
                            interactionSource = interactionSources[0],
                            modifier = Modifier
                                .height(ButtonDefaults.LargeContainerHeight)
                                .width(76.dp)
                                .animateWidth(interactionSources[0]),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ),
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                seekBy(-5_000)
                            }

                        ) {
                            Symbol(R.drawable.replay_5_24px, size = 28.dp, color = MaterialTheme.colorScheme.onSurface)
                        }
                    },
                    { state ->

                    }
                )


                customItem(
                    {
                        ToggleButton(
                            interactionSource = interactionSources[1],
                            modifier = Modifier
                                .weight(1f)
                                .height(ButtonDefaults.LargeContainerHeight)
                                .fillMaxWidth().animateWidth(interactionSources[1]),
                            colors = ToggleButtonDefaults.toggleButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                checkedContainerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            shapes = ToggleButtonDefaults.shapes(),
                            checked = isPlaying,
                            onCheckedChange = { checked ->
                                togglePlayback()
                            }

                        ) {
                            val size = ButtonDefaults.ExtraLargeContainerHeight
                            if (isPlaying) Symbol(R.drawable.pause_24px, color = MaterialTheme.colorScheme.onErrorContainer, size = 28.dp)
                            else Symbol(R.drawable.play_arrow_24px, color = MaterialTheme.colorScheme.onPrimaryContainer, size = 28.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(if (isPlaying) "Pause" else "Play",
                                color = if (isPlaying) MaterialTheme.colorScheme.onErrorContainer
                                else MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 24.sp)
                        }
                    },
                    { state -> }
                )


                customItem(
                    {
                        Button(
                            interactionSource = interactionSources[2],
                            modifier = Modifier
                                .height(ButtonDefaults.LargeContainerHeight)
                                .width(76.dp)
                                .animateWidth(interactionSources[2]),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ),
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                seekBy(10_000)
                            }

                        ) {

                            Symbol(R.drawable.forward_10_24px, size = 28.dp, color = MaterialTheme.colorScheme.onSurface)


                        }
                    },
                    { state ->

                    }
                )

            }


            }

            if (compact) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    waveformPane(Modifier.weight(1f).fillMaxHeight())
                    Spacer(Modifier.width(24.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) { controlsPane() }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    waveformPane(Modifier.fillMaxWidth().weight(1f))
                    Spacer(Modifier.height(24.dp))
                    controlsPane()
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

private fun formatMs(ms: Int): String {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(ms.toLong())
    val seconds = TimeUnit.MILLISECONDS.toSeconds(ms.toLong()) - TimeUnit.MINUTES.toSeconds(minutes)
    return String.format("%02d:%02d", minutes, seconds)
}

/**
 * Decodes [path] and returns [barCount] normalized loudness values (0..1) for the waveform.
 *
 * The decoded PCM is reduced to one energy value per small block of samples while decoding, so
 * memory use stays tiny no matter how long the recording is. (It used to keep every single
 * sample as a boxed Float in an ArrayList - hundreds of MB and constant GC for long recordings.)
 */
suspend fun computePeaksFromAudioFile(path: String, barCount: Int): FloatArray = withContext(Dispatchers.IO) {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    try {
        extractor.setDataSource(path)
        var audioTrackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIndex = i
                format = f
                break
            }
        }
        if (audioTrackIndex < 0 || format == null) {
            throw IllegalArgumentException("No audio track found")
        }

        extractor.selectTrack(audioTrackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!

        val codec = MediaCodec.createDecoderByType(mime)
        decoder = codec
        codec.configure(format, null, null, 0)
        codec.start()

        // Energy per block of samples (sum of squares + sample count), grown as needed.
        val blockSize = 512
        var blockSums = DoubleArray(1024)
        var blockCounts = IntArray(1024)
        var blocks = 0
        var curSum = 0.0
        var curCount = 0

        fun pushBlock() {
            if (blocks == blockSums.size) {
                blockSums = blockSums.copyOf(blocks * 2)
                blockCounts = blockCounts.copyOf(blocks * 2)
            }
            blockSums[blocks] = curSum
            blockCounts[blocks] = curCount
            blocks++
            curSum = 0.0
            curCount = 0
        }

        val info = MediaCodec.BufferInfo()
        var sawInputEOS = false
        var sawOutputEOS = false

        while (!sawOutputEOS) {
            ensureActive() // stop decoding as soon as the user leaves the screen

            if (!sawInputEOS) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val inputBuf = codec.getInputBuffer(inIndex)!!
                    val sampleSize = extractor.readSampleData(inputBuf, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawInputEOS = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            if (outIndex >= 0) {
                if (info.size > 0) {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        // 16-bit little-endian PCM, read straight from the codec buffer
                        val shorts = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        while (shorts.hasRemaining()) {
                            val v = shorts.get() / 32768.0
                            curSum += v * v
                            curCount++
                            if (curCount == blockSize) pushBlock()
                        }
                    }
                }
                codec.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    sawOutputEOS = true
                }
            }
        }
        if (curCount > 0) pushBlock()

        if (blocks == 0) {
            return@withContext FloatArray(barCount) { 0.02f + (it % 7) * 0.0045f }
        }

        // Combine blocks into bars (RMS over each bar's span of blocks).
        val peaks = FloatArray(barCount)
        for (b in 0 until barCount) {
            val from = (b.toLong() * blocks / barCount).toInt()
            val to = (((b + 1).toLong() * blocks / barCount).toInt()).coerceAtLeast(from + 1).coerceAtMost(blocks)
            var sumSq = 0.0
            var count = 0L
            for (k in from until to) {
                sumSq += blockSums[k]
                count += blockCounts[k]
            }
            peaks[b] = if (count > 0) sqrt(sumSq / count).toFloat() else 0f
        }

        val maxVal = peaks.maxOrNull()?.coerceAtLeast(1e-6f) ?: 1f
        for (i in peaks.indices) peaks[i] = (peaks[i] / maxVal).coerceIn(0f, 1f)

        return@withContext peaks
    } finally {
        try { decoder?.stop() } catch (_: Exception) {}
        try { decoder?.release() } catch (_: Exception) {}
        extractor.release()
    }
}

@Composable
private fun WaveformBars(
    audioSessionId: Int,
    progress: Float,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
    barCount: Int = 40,
    staticAmps: FloatArray? = null,
    barWidth: Dp = 8.dp,
    barSpacing: Dp = 4.dp,
    isUserSeeking: Boolean = false
) {
    val waveformRaw = remember { mutableStateOf<ByteArray?>(null) }

    DisposableEffect(audioSessionId, staticAmps) {
        var visualizer: Visualizer? = null
        if (staticAmps == null && audioSessionId > 0) {
            try {
                visualizer = Visualizer(audioSessionId).apply {
                    try {
                        val range = Visualizer.getCaptureSizeRange()
                        setCaptureSize(range[1])
                    } catch (_: Exception) {}
                    var lastCaptureNs = 0L
                    setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                            if (waveform == null) return
                            val now = System.nanoTime()
                            val elapsedNs = now - lastCaptureNs
                            if (elapsedNs < 28_000_000L) return
                            lastCaptureNs = now
                            waveformRaw.value = waveform.copyOf()
                        }
                        override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {}
                    }, Visualizer.getMaxCaptureRate() / 4, true, false)
                    enabled = true
                }
            } catch (e: Exception) {
                visualizer?.release()
                visualizer = null
                waveformRaw.value = null
            }
        }

        onDispose {
            try { visualizer?.enabled = false } catch (_: Exception) {}
            try { visualizer?.release() } catch (_: Exception) {}
            waveformRaw.value = null
        }
    }

    val targetAmps = remember { mutableStateListOf<Float>().apply { repeat(barCount) { add(0f) } } }
    val displayAmps = remember { mutableStateListOf<Float>().apply { repeat(barCount) { add(0f) } } }

    LaunchedEffect(staticAmps, barCount) {
        if (staticAmps != null && staticAmps.isNotEmpty()) {
            if (staticAmps.size == barCount) {
                for (i in 0 until barCount) targetAmps[i] = staticAmps[i].coerceIn(0f, 1f)
            } else {
                for (i in 0 until barCount) {
                    val start = (i * staticAmps.size) / barCount
                    val end = ((i + 1) * staticAmps.size) / barCount
                    var sum = 0f; var c = 0
                    for (j in start until end.coerceAtLeast(start + 1).coerceAtMost(staticAmps.size)) {
                        sum += staticAmps[j]; c++
                    }
                    targetAmps[i] = if (c > 0) (sum / c) else 0f
                }
            }
            // Show the shape immediately instead of growing it up from zero.
            for (i in 0 until barCount) displayAmps[i] = targetAmps[i]
        }
    }

    val waveformHistory = remember { ArrayDeque<FloatArray>() }
    LaunchedEffect(waveformRaw.value) {
        // A finished waveform is already on screen - don't overwrite it with the flat placeholder.
        if (staticAmps != null) return@LaunchedEffect
        val raw = waveformRaw.value
        if (raw == null || raw.isEmpty()) {
            for (i in 0 until barCount) targetAmps[i] = (0.02f + (i % 7) * 0.0045f)
            return@LaunchedEffect
        }

        val samples = raw.size
        val blockSize = max(1, samples / barCount)
        val curTargets = FloatArray(barCount)

        var idx = 0
        for (b in 0 until barCount) {
            var sumSq = 0f
            var count = 0
            var j = 0
            while (j < blockSize && idx < samples) {
                val v = (raw[idx].toInt() and 0xFF) - 128
                sumSq += (v * v).toFloat()
                count++
                idx++
                j++
            }
            val rms = if (count > 0) kotlin.math.sqrt((sumSq / count).toDouble()).toFloat() / 128f else 0f
            val amp = kotlin.math.log10(1f + 9f * rms).coerceIn(0f, 1f)
            curTargets[b] = amp
        }

        waveformHistory.addLast(curTargets)
        if (waveformHistory.size > 8) waveformHistory.removeFirst()

        val averaged = FloatArray(barCount) { 0f }
        waveformHistory.forEach { arr ->
            for (i in 0 until barCount) averaged[i] += arr[i]
        }
        val inv = 1f / waveformHistory.size
        for (i in 0 until barCount) targetAmps[i] = (averaged[i] * inv).coerceIn(0f, 1f)

        if (barCount >= 3) {
            val tmp = FloatArray(barCount) { 0f }
            for (i in 0 until barCount) {
                val prev = if (i - 1 >= 0) targetAmps[i - 1] else targetAmps[i]
                val next = if (i + 1 < barCount) targetAmps[i + 1] else targetAmps[i]
                tmp[i] = (prev + targetAmps[i] + next) / 3f
            }
            for (i in 0 until barCount) targetAmps[i] = tmp[i]
        }
    }

    LaunchedEffect(barCount) {
        val attackSpeed = 12f
        val decaySpeed = 6f
        var lastFrameNs = 0L

        while (true) {
            val frameNs = withFrameNanos { it }
            if (lastFrameNs == 0L) {
                lastFrameNs = frameNs
                continue
            }
            val dt = ((frameNs - lastFrameNs).coerceAtMost(50_000_000L)) / 1_000_000_000f
            lastFrameNs = frameNs

            var changed = false
            for (i in 0 until barCount) {
                val cur = displayAmps.getOrNull(i) ?: 0f
                val tgt = targetAmps.getOrNull(i) ?: 0f
                val speed = if (tgt > cur) attackSpeed else decaySpeed
                val coeff = 1f - exp(-speed * dt)
                val next = cur + (tgt - cur) * coeff
                val newValue = if (next < 0.0005f) 0f else next
                // Only write when the bar visibly moves; unchanged writes just force redraws.
                if (kotlin.math.abs(newValue - cur) > 0.0002f) {
                    displayAmps[i] = newValue
                    changed = true
                }
            }
            if (!changed) {
                // Everything has settled: stop asking for a frame every 16 ms until targets move.
                delay(100)
                lastFrameNs = 0L
            }
        }
    }

    val scrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val color = MaterialTheme.colorScheme

    var viewportWidthPx by remember { mutableStateOf(0) }

    val barWidthPx = with(density) { barWidth.toPx() }
    val spacingPx = with(density) { barSpacing.toPx() }
    val totalWidthPx = max(1f, (barWidthPx + spacingPx) * barCount - spacingPx)


    val padStartPx = viewportWidthPx / 2f
    val paddedTotalWidthPx = totalWidthPx + viewportWidthPx

    val waveformPointerModifier = Modifier
        .pointerInput(Unit) {
            detectTapGestures { tap ->
                val contentX = (scrollState.value + tap.x - padStartPx).coerceIn(0f, totalWidthPx)
                val frac = (contentX / totalWidthPx).coerceIn(0f, 1f)
                onSeek(frac)
                if (viewportWidthPx > 0) {
                    val targetScroll = (frac * totalWidthPx).coerceIn(0f, totalWidthPx)
                    coroutineScope.launch { scrollState.animateScrollTo(targetScroll.roundToInt()) }
                }
            }
        }
        .pointerInput(Unit) {
            detectDragGestures(
                onDrag = { change, dragAmount ->
                    change.consume()
                    coroutineScope.launch {
                        try {
                            scrollState.scrollBy(-dragAmount.x)
                        } catch (_: Exception) {}
                        val centerContentX =
                            (scrollState.value + (viewportWidthPx / 2f) - padStartPx).coerceIn(0f, totalWidthPx)
                        val frac = (centerContentX / totalWidthPx).coerceIn(0f, 1f)
                        onSeek(frac)
                    }
                },
                onDragEnd = {
                    val centerContentX =
                        (scrollState.value + (viewportWidthPx / 2f) - padStartPx).coerceIn(0f, totalWidthPx)
                    val frac = (centerContentX / totalWidthPx).coerceIn(0f, 1f)
                    onSeek(frac)
                }
            )
        }

    Box(
        modifier = modifier
            .fillMaxHeight(0.7f)
            .padding(vertical = 8.dp, horizontal = 6.dp)
            .onSizeChanged { viewportWidthPx = it.width }
            .horizontalScroll(scrollState),
        contentAlignment = Alignment.CenterStart
    ) {
        LaunchedEffect(progress, totalWidthPx, viewportWidthPx, isUserSeeking) {
            if (viewportWidthPx <= 0) return@LaunchedEffect
            if (isUserSeeking) return@LaunchedEffect
            val clamped = progress.coerceIn(0f, 1f)
            val targetScroll = (clamped * totalWidthPx).coerceIn(0f, totalWidthPx)
            if (!scrollState.isScrollInProgress) {
                try {
                    scrollState.animateScrollTo(
                        targetScroll.roundToInt(),
                        animationSpec = tween(durationMillis = 120, easing = LinearOutSlowInEasing)
                    )
                } catch (_: Exception) {}
            }
        }

        Canvas(
            modifier = Modifier
                .width(with(density) { (paddedTotalWidthPx / density.density).dp })
                .fillMaxHeight()
                .then(waveformPointerModifier)
        ) {
            val contentW = size.width
            val contentH = size.height

            val inactiveColor = color.outlineVariant
            val activeColor = color.primary

            val viewportCenterGlobalX = (scrollState.value + (viewportWidthPx / 2f)).coerceIn(0f, contentW)

            var x = padStartPx
            for (i in 0 until barCount) {
                val amp = displayAmps.getOrNull(i) ?: 0f
                val barH = max(contentH * 0.06f, contentH * amp * 0.92f)
                val top = (contentH - barH) / 2f
                val left = x
                val centerOfBar = left + barWidthPx / 2f

                val rectColor = if (centerOfBar <= viewportCenterGlobalX) activeColor else inactiveColor

                drawRoundRect(
                    color = rectColor,
                    topLeft = Offset(left, top),
                    size = androidx.compose.ui.geometry.Size(barWidthPx, barH),
                    cornerRadius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)
                )
                x += barWidthPx + spacingPx
            }

            val rectWidth = 10f
            val rectLeft = viewportCenterGlobalX - rectWidth / 2f

            drawRoundRect(
                color = color.secondary,
                topLeft = Offset(rectLeft, 0f),
                size = Size(rectWidth, contentH),
                cornerRadius = CornerRadius(rectWidth / 2f, rectWidth / 2f)
            )
        }

    }
}

