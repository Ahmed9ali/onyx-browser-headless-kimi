package com.onyx.browser.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.DisposableEffect
import android.widget.FrameLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onyx.browser.R
import com.onyx.browser.R.drawable
import com.onyx.browser.automation.session.AutomationSessionManager
import com.onyx.browser.automation.session.AutomationSessionState
import com.onyx.browser.automation.session.SessionStatus
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every background session on its own card: status, mode, site, step x of y, progress, current operation, times, error and log.
 * Each card shows ITS session's state; nothing here reads a global "current status".
 */
@Composable
fun AutomationSessionsScreen(
    onBack: () -> Unit,
    onOpenScript: (String) -> Unit,
) {
    val context = LocalContext.current
    val sessions by AutomationSessionManager.registry.sessions.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var limit by remember { mutableLongStateOf(AutomationSessionManager.maxConcurrent(context).toLong()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AutomationTheme.colors.backgrounds.background),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AutomationTheme.colors.backgrounds.surface)
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    painter = painterResource(drawable.ic_arrow_left_24),
                    contentDescription = stringResource(R.string.automation_back),
                    tint = AutomationTheme.colors.icons.primary,
                )
            }
            Text(
                text = "Automation Sessions",
                color = AutomationTheme.colors.text.primary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            // how many may run at once
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(AutomationTheme.colors.backgrounds.surface)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Parallel sessions", color = AutomationTheme.colors.text.primary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "Up to $limit at once. The device allows ${AutomationSessionManager.safeLimit()} right now (memory and CPU); more are queued.",
                        color = AutomationTheme.colors.text.secondary, fontSize = 12.sp,
                    )
                }
                CompactButton(text = "-", modifier = Modifier.width(44.dp), onClick = { limit = (limit - 1).coerceAtLeast(1); AutomationSessionManager.setMaxConcurrent(context, limit.toInt()) })
                Spacer(Modifier.width(8.dp))
                CompactButton(text = "+", modifier = Modifier.width(44.dp), onClick = { limit = (limit + 1).coerceAtMost(4); AutomationSessionManager.setMaxConcurrent(context, limit.toInt()) })
            }
            Spacer(Modifier.height(12.dp))

            if (sessions.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "No background sessions yet.\nTurn on Headless Mode in a script and run it.",
                        color = AutomationTheme.colors.text.secondary, fontSize = 15.sp,
                    )
                }
            }
            sessions.sortedByDescending { it.queuedAtMillis }.forEach { s ->
                SessionCard(s, now, onOpenScript)
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun SessionCard(s: AutomationSessionState, now: Long, onOpenScript: (String) -> Unit) {
    val context = LocalContext.current
    var showLogs by remember(s.sessionId) { mutableStateOf(false) }
    var watching by remember(s.sessionId) { mutableStateOf(false) }
    if (watching) SessionWatchDialog(s.sessionId) { watching = false }
    val statusColor = when (s.status) {
        SessionStatus.RUNNING -> AutomationTheme.colors.brand.accentBlue
        SessionStatus.FAILED -> AutomationTheme.colors.text.destructive
        else -> AutomationTheme.colors.text.secondary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AutomationTheme.colors.backgrounds.surface)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.scriptName, color = AutomationTheme.colors.text.primary, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(s.status.name.lowercase().replaceFirstChar { it.uppercase() }, color = statusColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            "Session ${s.sessionId} - ${if (s.headless) "Headless" else "Visible"}" + if (s.emailProvider.isNotEmpty()) " - test inbox: ${s.emailProvider}" else "",
            color = AutomationTheme.colors.text.secondary, fontSize = 12.sp,
        )
        if (s.currentUrl.isNotBlank()) Text(s.currentUrl, color = AutomationTheme.colors.text.secondary, fontSize = 12.sp, maxLines = 1)
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(
            progress = { s.progressPercent / 100f },
            modifier = Modifier.fillMaxWidth(),
            color = AutomationTheme.colors.brand.accentBlue,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Step ${s.currentStep} of ${s.totalSteps} - ${s.completedSteps} done, ${s.remainingSteps} left - ${s.progressPercent}%" +
                if (s.cyclesTotal > 1) " - run ${(s.cyclesDone + 1).coerceAtMost(s.cyclesTotal)} of ${s.cyclesTotal}" else "",
            color = AutomationTheme.colors.text.primary, fontSize = 13.sp,
        )
        if (s.currentOperation.isNotBlank()) Text(s.currentOperation, color = AutomationTheme.colors.text.secondary, fontSize = 12.sp)
        val started = if (s.startedAtMillis > 0) SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(s.startedAtMillis)) else "-"
        val secs = s.durationMillis(now) / 1000
        Text("Started $started - Duration ${secs / 60}m ${secs % 60}s", color = AutomationTheme.colors.text.secondary, fontSize = 12.sp)
        if (s.error.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(s.error, color = AutomationTheme.colors.text.destructive, fontSize = 13.sp)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            if (!s.isFinished) {
                CompactButton(text = "Stop", modifier = Modifier.weight(1f), onClick = { AutomationSessionManager.stop(s.sessionId) })
                if (s.status == SessionStatus.RUNNING) {
                    CompactButton(text = "Watch", modifier = Modifier.weight(1f), onClick = { watching = true })
                }
            } else {
                CompactButton(text = "Retry", modifier = Modifier.weight(1f), onClick = { AutomationSessionManager.retry(context, s.sessionId) })
                CompactButton(text = "Remove", modifier = Modifier.weight(1f), onClick = { AutomationSessionManager.remove(s.sessionId) })
            }
            CompactButton(text = if (showLogs) "Hide logs" else "Logs", modifier = Modifier.weight(1f), onClick = { showLogs = !showLogs })
        }
        Spacer(Modifier.height(8.dp))
        CompactButton(text = "Open script", modifier = Modifier.fillMaxWidth(), onClick = { onOpenScript(s.scriptId) })
        if (showLogs) {
            Spacer(Modifier.height(8.dp))
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val lines = AutomationSessionManager.registry.logger(s.sessionId)?.snapshot().orEmpty().takeLast(80)
            // the log is re-read every second (now changes), so it follows the run
            Text(
                text = if (now < 0) "" else lines.joinToString("\n") { line ->
                    val ts = line.substringBefore('|').toLongOrNull()
                    (if (ts != null) fmt.format(Date(ts)) + "  " else "") + line.substringAfter('|')
                }.ifBlank { "No log lines yet." },
                color = AutomationTheme.colors.text.secondary,
                fontSize = 11.sp,
            )
        }
    }
}


/** A fixed-height button that never wraps its label (the shared button grows and wraps inside a narrow card). */
@Composable
private fun CompactButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(shape)
            .border(1.dp, AutomationTheme.colors.brand.accentBlue, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = AutomationTheme.colors.brand.accentBlue, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/**
 * The eye: the page the script is working in, live, in a window. It is the same WebView the script drives (scaled down, not
 * re-laid-out), so what you see is what the script sees. View only: touches do not reach it. Closing this window does NOT stop the script.
 */
@Composable
private fun SessionWatchDialog(sessionId: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val cfg = LocalConfiguration.current
    val dm = ctx.resources.displayMetrics
    val sessions by AutomationSessionManager.registry.sessions.collectAsState()
    val s = sessions.firstOrNull { it.sessionId == sessionId }
    // the preview is as wide as the window allows and at most ~60% of the screen high
    val scale = minOf(((cfg.screenWidthDp - 56) * dm.density) / dm.widthPixels, (dm.heightPixels * 0.6f) / dm.heightPixels)
    val container = remember { FrameLayout(ctx).apply { clipChildren = true } }
    var shown by remember { mutableStateOf(false) }
    DisposableEffect(sessionId) {
        shown = AutomationSessionManager.startWatch(sessionId, container, scale)
        onDispose { AutomationSessionManager.stopWatch(sessionId, container) }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            modifier = Modifier
                .padding(16.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(AutomationTheme.colors.backgrounds.surface)
                .padding(12.dp),
        ) {
            Text(s?.scriptName ?: "Session", color = AutomationTheme.colors.text.primary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            if (s != null) {
                Text("Step ${s.currentStep} of ${s.totalSteps} - ${s.currentOperation}", color = AutomationTheme.colors.text.secondary, fontSize = 12.sp, maxLines = 2)
            }
            Spacer(Modifier.height(8.dp))
            AndroidView(
                factory = { container },
                modifier = Modifier
                    .width(((dm.widthPixels * scale) / dm.density).dp)
                    .height(((dm.heightPixels * scale) / dm.density).dp)
                    .clip(RoundedCornerShape(8.dp)),
            )
            if (!shown) {
                Text("This session has ended, so there is no page to show.", color = AutomationTheme.colors.text.secondary, fontSize = 12.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text("Closing this window does not stop the script.", color = AutomationTheme.colors.text.secondary, fontSize = 11.sp)
            Spacer(Modifier.height(8.dp))
            CompactButton(text = "Close", modifier = Modifier.fillMaxWidth(), onClick = onClose)
        }
    }
}
