package dev.anilbeesetti.nextplayer.feature.player.state

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.anilbeesetti.nextplayer.core.ui.R as coreUiR
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** TV 全屏下上下键调倍速的步进与边界（与播放速度选择器一致）。 */
private const val SPEED_STEP = 0.1f
private const val MIN_SPEED = 0.2f
private const val MAX_SPEED = 4.0f

/**
 * 本地速度基准的有效期。MediaController.setPlaybackSpeed 是乐观更新，但本 fork 每次
 * 调速都会触发音频重选（setTrackSelectionParameters），随之而来的 PlayerInfo 回传会把
 * player.playbackParameters.speed 短暂覆盖回旧值。若每次按键都从读回值算，单击就会卡在
 * 第一档（1.1/0.9），只有长按能在回传覆盖前连涨。有效期内的连按一律以本地基准累加。
 */
private const val SPEED_BASE_TTL_MS = 1500L

@Composable
internal fun rememberPlayerKeyInputState(
    player: Player,
    controls: ControlsVisibilityState,
    seekIncrementMs: Long,
    dpadUpDown: Int? = null,
): PlayerKeyInputState {
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val audioManager = LocalContext.current.getSystemService(AudioManager::class.java)
    val state = remember(
        player,
        controls,
        seekIncrementMs,
        dpadUpDown,
    ) {
        PlayerKeyInputState(
            player = player,
            controls = controls,
            seekIncrementMs = seekIncrementMs,
            coroutineScope = coroutineScope,
            context = context,
            dpadUpDown = dpadUpDown,
        ) { up ->
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI,
            )
        }
    }
    DisposableEffect(key1 = state) { onDispose { state.cancelPendingReset() } }
    return state
}

@Stable
internal class PlayerKeyInputState(
    private val player: Player,
    private val controls: ControlsVisibilityState,
    private val seekIncrementMs: Long,
    private val coroutineScope: CoroutineScope,
    private val context: Context,
    private val dpadUpDown: Int? = null,
    private val adjustVolume: (Boolean) -> Unit = {},
) {
    var isSeeking: Boolean by mutableStateOf(value = false)
        private set

    var seekOffsetMs: Long by mutableLongStateOf(value = 0L)
        private set

    var seekPositionMs: Long by mutableLongStateOf(value = 0L)
        private set

    private var resetJob: Job? = null

    // 本地速度基准：见 [SPEED_BASE_TTL_MS]。null 表示尚未建立，回退到 player 读回值。
    private var speedBase: Float? = null
    private var speedBaseAtMs: Long = 0L

    @OptIn(UnstableApi::class)
    fun onKeyEvent(keyEvent: KeyEvent): Boolean {
        if (keyEvent.key == Key.Back && !controls.controlsLocked) {
            if (!controls.controlsVisible) return false // controls already hidden: let BACK exit
            if (keyEvent.type == KeyEventType.KeyUp) controls.hideControls()
            return true
        }
        if (keyEvent.type != KeyEventType.KeyDown) return false
        if (controls.controlsLocked) {
            return when (keyEvent.key) {
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                    if (controls.controlsVisible) {
                        controls.unlockControls()
                    } else {
                        controls.showControls()
                    }
                    true
                }

                else -> {
                    controls.showControls()
                    false
                }
            }
        }

        fun seekBy(deltaMs: Long) {
            val duration = player.duration
            val target = (player.currentPosition + deltaMs).coerceAtLeast(minimumValue = 0)
            player.seekTo(
                if (duration > 0) {
                    target.coerceAtMost(maximumValue = duration)
                } else {
                    target
                },
            )
        }

        fun togglePlayPause() {
            if (player.isPlaying) player.pause() else player.play()
        }

        return when (keyEvent.key) {
            Key.MediaPlayPause, Key.Spacebar -> {
                togglePlayPause()
                controls.showControls()
                true
            }

            Key.MediaPlay -> {
                player.play()
                controls.showControls()
                true
            }

            Key.MediaPause -> {
                player.pause()
                controls.showControls()
                true
            }

            Key.MediaFastForward -> {
                seekBy(deltaMs = seekIncrementMs)
                controls.showControls()
                true
            }

            Key.MediaRewind -> {
                seekBy(deltaMs = -seekIncrementMs)
                controls.showControls()
                true
            }

            Key.MediaNext -> {
                player.seekToNext()
                controls.showControls()
                true
            }

            Key.MediaPrevious -> {
                player.seekToPrevious()
                controls.showControls()
                true
            }

            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                val wereHidden = !controls.controlsVisible
                if (wereHidden) {
                    // 播放中控制栏隐藏：一次 OK 直接暂停/继续，而不是先只弹出控制栏。
                    togglePlayPause()
                    controls.showControls()
                }
                wereHidden
            }

            Key.DirectionLeft -> {
                if (!controls.controlsVisible) {
                    seekBy(deltaMs = -seekIncrementMs)
                    showSeekFeedback(deltaMs = -seekIncrementMs)
                    true
                } else {
                    controls.showControls()
                    false
                }
            }

            Key.DirectionRight -> {
                if (!controls.controlsVisible) {
                    seekBy(deltaMs = seekIncrementMs)
                    showSeekFeedback(deltaMs = seekIncrementMs)
                    true
                } else {
                    controls.showControls()
                    false
                }
            }

            Key.DirectionUp, Key.DirectionDown -> {
                if (!controls.controlsVisible) {
                    val delta = if (keyEvent.key == Key.DirectionUp) SPEED_STEP else -SPEED_STEP
                    when (dpadUpDown) {
                        // 0 = 调系统音量；1 = 切上一个/下一个媒体项；2 = 调倍速。
                        // 未配置（null）或其它值默认走调倍速，保持本 fork 原有 TV 行为。
                        0 -> adjustVolume(keyEvent.key == Key.DirectionUp)
                        1 -> if (keyEvent.key == Key.DirectionUp) {
                            player.seekToNextMediaItem()
                        } else {
                            player.seekToPreviousMediaItem()
                        }

                        else -> changeSpeedBy(delta)
                    }
                    true
                } else {
                    controls.showControls()
                    false
                }
            }

            else -> false
        }
    }

    internal fun cancelPendingReset() {
        resetJob?.cancel()
        resetJob = null
    }

    /**
     * 按步进调整播放速度。
     *
     * 当前速度优先取本地基准（[speedBase]）：UI 层的 player 是 MediaController，
     * setPlaybackSpeed 虽是乐观更新，但本 fork 每次调速都会触发服务端音频重选，
     * 紧随的 PlayerInfo 回传会把 player.playbackParameters.speed 临时覆盖回旧值。
     * 若每步都从读回值累加，单击就会卡在 1.1/0.9，只有长按能连涨。
     * 基准在 [SPEED_BASE_TTL_MS] 内有效（覆盖正常连按间隔），过期后重新以 player 读回值
     * 为准，这样通过 UI 速度选择器 / API 从外部改过的速度也能被正确接续。
     *
     * 读回值必须走 [Player.getPlaybackParameters]`.speed`：该 media3 版本下
     * `player.playbackSpeed` 属性未解析。每步都做十分位量化，避免 0.1f 反复累加
     * 产生 1.2999998 这类浮点漂移（Toast 用 %.1f 格式化，量化后显示与实际一致）。
     */
    private fun changeSpeedBy(delta: Float) {
        val now = SystemClock.elapsedRealtime()
        val playerSpeed = (player.playbackParameters.speed * 10f).roundToInt() / 10f
        val current = speedBase?.takeIf { now - speedBaseAtMs <= SPEED_BASE_TTL_MS }
            ?: playerSpeed
        val target = (((current + delta) * 10f).roundToInt() / 10f).coerceIn(
            MIN_SPEED,
            MAX_SPEED,
        )
        speedBase = target
        speedBaseAtMs = now
        // 跟本地基准比，而不是被回传覆盖的 playerSpeed：否则下键回退时若读回值
        // 恰好等于 target 就会漏下发，UI 与实际速度对不上。
        if (target != current) player.setPlaybackSpeed(target)
        Toast.makeText(
            context,
            context.getString(
                coreUiR.string.fast_playback_speed,
                target,
            ),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun showSeekFeedback(deltaMs: Long) {
        if (!isSeeking) seekOffsetMs = 0L
        seekOffsetMs += deltaMs
        seekPositionMs = player.currentPosition
        isSeeking = true
        resetJob?.cancel()
        resetJob = coroutineScope.launch {
            delay(1.seconds)
            isSeeking = false
        }
    }
}
