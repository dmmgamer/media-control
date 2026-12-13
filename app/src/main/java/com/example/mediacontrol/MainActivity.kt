package com.example.mediacontrol

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

private const val TEST_SECONDS = 5

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) {
                    darkColorScheme()
                } else {
                    lightColorScheme()
                }
            ) {
                MediaControlScreen()
            }
        }
    }
}

@Composable
private fun MediaControlScreen() {
    val context = LocalContext.current
    val track by AppState.track.collectAsStateWithLifecycle()
    val isPlaying by AppState.isPlaying.collectAsStateWithLifecycle()
    val timerEndAt by AppState.timerEndAt.collectAsStateWithLifecycle()
    val serviceRunning by AppState.serviceRunning.collectAsStateWithLifecycle()

    var listenerEnabled by remember { mutableStateOf(hasNotificationListenerAccess(context)) }
    var postNotificationsGranted by remember { mutableStateOf(hasPostNotifications(context)) }
    var batteryExempt by remember {
        mutableStateOf(
            context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> postNotificationsGranted = granted }

    LifecycleResumeEffect(Unit) {
        listenerEnabled = hasNotificationListenerAccess(context)
        postNotificationsGranted = hasPostNotifications(context)
        batteryExempt = context.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose { }
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(timerEndAt) {
        while (timerEndAt > 0L) {
            now = System.currentTimeMillis()
            delay(1000L)
        }
        now = System.currentTimeMillis()
    }
    val remaining = (timerEndAt - now).coerceAtLeast(0L)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineSmall
        )

        if (!listenerEnabled) {
            PermissionCard(
                text = stringResource(R.string.need_listener_access),
                buttonText = stringResource(R.string.grant_listener_access),
                onClick = {
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            )
        }

        if (!postNotificationsGranted) {
            PermissionCard(
                text = stringResource(R.string.need_post_notifications),
                buttonText = stringResource(R.string.grant_post_notifications),
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            )
        }

        if (!batteryExempt) {
            PermissionCard(
                text = stringResource(R.string.need_battery_exemption),
                buttonText = stringResource(R.string.grant_battery_exemption),
                onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:${context.packageName}"))
                    )
                }
            )
        }

        TrackCard(track = track, isPlaying = isPlaying)

        TransportRow(
            isPlaying = isPlaying,
            enabled = listenerEnabled,
            onPrevious = { sendAction(context, MediaControlService.ACTION_PREVIOUS) },
            onPlayPause = { sendAction(context, MediaControlService.ACTION_PLAY_PAUSE) },
            onNext = { sendAction(context, MediaControlService.ACTION_NEXT) }
        )

        SleepTimerCard(
            remaining = remaining,
            enabled = listenerEnabled,
            onSelect = { minutes ->
                sendAction(context, MediaControlService.ACTION_START_TIMER, minutes * 60)
            },
            onTest = {
                sendAction(context, MediaControlService.ACTION_START_TIMER, TEST_SECONDS)
            },
            onCancel = { sendAction(context, MediaControlService.ACTION_CANCEL_TIMER) }
        )

        OutlinedButton(
            onClick = {
                if (serviceRunning) {
                    stopControlService(context)
                } else {
                    startControlService(context)
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(
                    if (serviceRunning) R.string.stop_lock_screen_panel else R.string.start_lock_screen_panel
                )
            )
        }
    }
}

@Composable
private fun PermissionCard(text: String, buttonText: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = text, color = MaterialTheme.colorScheme.onErrorContainer)
            Button(onClick = onClick) { Text(buttonText) }
        }
    }
}

@Composable
private fun TrackCard(track: TrackInfo, isPlaying: Boolean) {
    val fallbackTitle = stringResource(R.string.no_track)
    val playingLabel = stringResource(if (isPlaying) R.string.state_playing else R.string.state_paused)

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val art = track.art
            if (art != null) {
                Image(
                    bitmap = art.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = track.title.ifBlank { fallbackTitle },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (track.artist.isNotBlank()) {
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (track.album.isNotBlank()) {
                    Text(
                        text = track.album,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = playingLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun TransportRow(
    isPlaying: Boolean,
    enabled: Boolean,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilledTonalIconButton(
            onClick = onPrevious,
            enabled = enabled,
            modifier = Modifier.size(56.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.SkipPrevious,
                contentDescription = stringResource(R.string.action_previous)
            )
        }

        Spacer(modifier = Modifier.width(20.dp))

        FilledIconButton(
            onClick = onPlayPause,
            enabled = enabled,
            modifier = Modifier.size(80.dp)
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = stringResource(
                    if (isPlaying) R.string.action_pause else R.string.action_play
                ),
                modifier = Modifier.size(40.dp)
            )
        }

        Spacer(modifier = Modifier.width(20.dp))

        FilledTonalIconButton(
            onClick = onNext,
            enabled = enabled,
            modifier = Modifier.size(56.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = stringResource(R.string.action_next)
            )
        }
    }
}

@Composable
private fun SleepTimerCard(
    remaining: Long,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
    onTest: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(imageVector = Icons.Filled.Timer, contentDescription = null)
                Text(
                    text = stringResource(R.string.sleep_timer),
                    style = MaterialTheme.typography.titleMedium
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                listOf(60, 120, 160).forEach { minutes ->
                    FilledTonalButton(
                        onClick = { onSelect(minutes) },
                        enabled = enabled,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = stringResource(R.string.minutes_format, minutes))
                    }
                }
            }

            OutlinedButton(
                onClick = onTest,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = stringResource(R.string.test_5_seconds))
            }

            if (remaining > 0L) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = stringResource(R.string.timer_remaining, formatRemaining(remaining)),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    TextButton(onClick = onCancel) {
                        Text(text = stringResource(R.string.action_cancel_timer))
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.timer_hint),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
