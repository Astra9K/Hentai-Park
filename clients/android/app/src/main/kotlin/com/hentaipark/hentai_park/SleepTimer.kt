package com.hentaipark.hentai_park

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay

/**
 * 睡眠定时只保存在本次运行中。换集会重建播放器，所以状态放在播放器之外，倒计时不受换集影响。
 * 只在主线程读写。
 */
internal object SleepTimer {
    val choices = listOf(10, 15, 30, 45, 60, 90)

    /** 到点时刻，按 elapsedRealtime 计，休眠时间也计入；0 表示没有倒计时。 */
    var deadline by mutableLongStateOf(0L)
        private set
    var minutes by mutableIntStateOf(0)
        private set
    var afterCurrent by mutableStateOf(false)
        private set

    val remaining: Long get() = if (deadline == 0L) 0L else (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    fun start(length: Int) {
        afterCurrent = false
        minutes = length
        deadline = SystemClock.elapsedRealtime() + length * 60_000L
    }

    fun stopAfterCurrent() {
        cancel()
        afterCurrent = true
    }

    fun cancel() {
        deadline = 0L
        minutes = 0
        afterCurrent = false
    }

    /** 当前内容自然结束时调用。返回 true 表示应停在这里，不再连播。 */
    fun finishCurrent(): Boolean {
        if (!afterCurrent) return false
        cancel()
        return true
    }

    fun label(prefs: ReaderPreferences): String? = when {
        afterCurrent -> prefs.tr("播完当前内容后停止")
        remaining > 0L -> prefs.tr("剩余 {time}", mapOf("time" to videoTime(remaining)))
        else -> null
    }
}

/** 由正在显示的播放器挂载。到点时先清除定时再暂停，之后手动播放不会被再次打断。 */
@Composable
internal fun SleepTimerEffect(prefs: ReaderPreferences, pause: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val stop by rememberUpdatedState(pause)
    val deadline = SleepTimer.deadline
    LaunchedEffect(deadline) {
        if (deadline == 0L) return@LaunchedEffect
        // 没有播放器时已经到点，新打开的内容照常播放。
        if (SleepTimer.remaining == 0L) {
            SleepTimer.cancel()
            return@LaunchedEffect
        }
        // delay 在设备休眠时不走时，分段等待并按真实时间复核。
        while (true) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0L) break
            delay(left.coerceAtMost(15_000L))
        }
        SleepTimer.cancel()
        stop()
        showParkToast(context, prefs.tr("睡眠定时已结束，已暂停播放"))
    }
}

@Composable
internal fun SleepTimerSheet(
    prefs: ReaderPreferences,
    dismiss: () -> Unit,
    allowAfterCurrent: Boolean = true,
    darkTheme: Boolean = false,
) {
    AdaptiveSheet(onDismiss = dismiss, prefs = prefs, darkTheme = darkTheme) {
        var status by remember { mutableStateOf(SleepTimer.label(prefs)) }
        LaunchedEffect(SleepTimer.deadline, SleepTimer.afterCurrent) {
            while (true) {
                status = SleepTimer.label(prefs)
                delay(500)
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = ParkGap.m)
                .navigationBarsPadding(),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page)) {
                Text(
                    prefs.tr("睡眠定时"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                status?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(ParkGap.s))
            SleepChoice(prefs.tr("关闭"), SleepTimer.deadline == 0L && !SleepTimer.afterCurrent) {
                SleepTimer.cancel()
                dismiss()
            }
            if (allowAfterCurrent) SleepChoice(prefs.tr("播完当前内容后停止"), SleepTimer.afterCurrent) {
                SleepTimer.stopAfterCurrent()
                dismiss()
            }
            for (length in SleepTimer.choices) {
                SleepChoice(
                    prefs.tr("{count} 分钟", mapOf("count" to length.toString())),
                    SleepTimer.deadline != 0L && SleepTimer.minutes == length,
                ) {
                    SleepTimer.start(length)
                    dismiss()
                }
            }
        }
    }
}

@Composable
private fun SleepChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        colors = ListItemDefaults.colors(
            containerColor = if (selected) colors.secondaryContainer else Color.Transparent,
            headlineColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
        ),
        headlineContent = { Text(label) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
