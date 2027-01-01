package com.onyx.browser.automation

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onyx.browser.R
import com.onyx.browser.R.drawable

@Composable
fun MyScriptsScreen(
    onBack: () -> Unit,
    onScriptClick: (String) -> Unit,
    onOpenSessions: () -> Unit = {},
) {
    var scriptToDelete by remember { mutableStateOf<String?>(null) }
    var scriptToRename by remember { mutableStateOf<String?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var overflowMenuFor by remember { mutableStateOf<String?>(null) }
    var scriptToRun by remember { mutableStateOf<AutomationScript?>(null) }
    var runCountInput by remember { mutableStateOf("1") }
    val screenContext = LocalContext.current
    var scriptToImport by remember { mutableStateOf<AutomationScript?>(null) }
    val pickScriptFile = rememberLauncherForActivityResult(PickAnyFile()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val found = ScriptShareController.fromFile(screenContext, uri)
        if (found == null) Toast.makeText(screenContext, "This is not a shared script .txt file", Toast.LENGTH_LONG).show()
        else scriptToImport = found
    }

    val scripts = AutomationScriptRepository.scripts.value.sortedByDescending { it.createdAt }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AutomationTheme.colors.backgrounds.background),
    ) {
        // Top bar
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
                text = "My Scripts",
                color = AutomationTheme.colors.text.primary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { pickScriptFile.launch(Unit) }) {
                Text("Import", color = AutomationTheme.colors.brand.accentBlue, fontSize = 14.sp)
            }
        }

        if (scripts.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No scripts saved yet.",
                    color = AutomationTheme.colors.text.secondary,
                    fontSize = 15.sp,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                scripts.forEach { script ->
                    ScriptRow(
                        script = script,
                        isOverflowOpen = overflowMenuFor == script.id,
                        onCardClick = { onScriptClick(script.id) },
                        onPlayClick = {
                            runCountInput = "1"
                            scriptToRun = script
                        },
                        onOverflowClick = {
                            overflowMenuFor = if (overflowMenuFor == script.id) null else script.id
                        },
                        onRenameClick = {
                            scriptToRename = script.id
                            renameInput = script.name
                            overflowMenuFor = null
                        },
                        onShareClick = {
                            overflowMenuFor = null
                            ScriptShareController.share(screenContext, script)
                        },
                        onDeleteClick = {
                            scriptToDelete = script.id
                            overflowMenuFor = null
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    scriptToDelete?.let { id ->
        InAppConfirmDialog(
            title = "Delete Script?",
            message = "Are you sure you want to delete this script?",
            confirmLabel = "Delete",
            cancelLabel = "Cancel",
            onConfirm = {
                AutomationScriptRepository.deleteScript(id)
                scriptToDelete = null
            },
            onDismiss = { scriptToDelete = null },
        )
    }

    scriptToImport?.let { script ->
        InAppConfirmDialog(
            title = "Import script?",
            message = "\"${script.name}\"\n${script.steps.size} steps on ${script.host}\n\nWhen run, it types your data into that site. Import it only from someone you trust.",
            confirmLabel = "Import",
            cancelLabel = "Cancel",
            onConfirm = {
                AutomationScriptRepository.saveScript(script)
                scriptToImport = null
            },
            onDismiss = { scriptToImport = null },
        )
    }

    scriptToRun?.let { script ->
        VaultRepository.init(screenContext)
        val available = VaultRepository.groups.value
            .filter { g -> script.groupNames.any { it.equals(g.name, ignoreCase = true) } }
            .minOfOrNull { it.unusedCount }
        // Headless runs in the background (watch it in Sessions); the choice is remembered per script.
        var runHeadless by remember(script.id) { mutableStateOf(script.headless) }
        InAppInputDialog(
            title = if (available != null) "Run how many times? ($available data sets available)" else "Run how many times?",
            value = runCountInput,
            onValueChange = { runCountInput = it.filter(Char::isDigit).take(3) },
            confirmLabel = "Run",
            cancelLabel = "Cancel",
            onConfirm = {
                val times = (runCountInput.toIntOrNull() ?: 1).coerceIn(1, 999)
                scriptToRun = null
                if (runHeadless != script.headless) AutomationScriptRepository.saveScript(script.copy(headless = runHeadless))
                if (runHeadless) {
                    com.onyx.browser.automation.session.AutomationSessionManager.start(screenContext, script.copy(headless = true), times)
                    onOpenSessions()
                } else {
                    AutomationEngine.launchScriptFromList(script, screenContext, times)
                }
            },
            onDismiss = { scriptToRun = null },
            extra = {
                DdgSwitchRow(
                    title = "Headless",
                    subtitle = if (runHeadless) "Runs in the background in a new temporary profile. Watch it in Sessions." else "Runs in a visible tab, in the profile new tabs use.",
                    checked = runHeadless,
                    onCheckedChange = { runHeadless = it },
                )
            },
        )
    }

    scriptToRename?.let { id ->
        InAppInputDialog(
            title = "Rename Script",
            value = renameInput,
            onValueChange = { renameInput = it },
            confirmLabel = "Save",
            cancelLabel = "Cancel",
            onConfirm = {
                AutomationScriptRepository.renameScript(id, renameInput)
                scriptToRename = null
            },
            onDismiss = { scriptToRename = null },
        )
    }
}

@Composable
private fun ScriptRow(
    script: AutomationScript,
    isOverflowOpen: Boolean,
    onCardClick: () -> Unit,
    onPlayClick: () -> Unit,
    onOverflowClick: () -> Unit,
    onRenameClick: () -> Unit,
    onShareClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    color = AutomationTheme.colors.backgrounds.surface,
                    shape = RoundedCornerShape(12.dp),
                )
                .clickable(onClick = onCardClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(drawable.ic_automation_24),
                contentDescription = null,
                tint = AutomationTheme.colors.brand.accentBlue,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = script.name,
                    color = AutomationTheme.colors.text.primary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "${script.host} · ${script.steps.size} steps",
                    color = AutomationTheme.colors.text.secondary,
                    fontSize = 13.sp,
                )
            }
            
            // FIXED: Play button with the soft blue background
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(AutomationTheme.colors.brand.accentBlue.copy(alpha = 0.1f))
                    .clickable { onPlayClick() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.play_arrow_24px), 
                    contentDescription = "Run Script",
                    tint = AutomationTheme.colors.brand.accentBlue,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(Modifier.width(8.dp))

            IconButton(onClick = onOverflowClick) {
                Icon(
                    painter = painterResource(drawable.ic_menu_hamburger_24),
                    contentDescription = "More options",
                    tint = AutomationTheme.colors.icons.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (isOverflowOpen) {
            Spacer(Modifier.height(4.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        color = AutomationTheme.colors.backgrounds.surface,
                        shape = RoundedCornerShape(12.dp),
                    )
                    .padding(vertical = 4.dp),
            ) {
                OverflowRow(
                    icon = drawable.ic_edit_24,
                    label = "Rename",
                    onClick = onRenameClick,
                )
                OverflowRow(
                    icon = drawable.ic_share,
                    label = "Share",
                    onClick = onShareClick,
                )
                OverflowRow(
                    icon = drawable.ic_fire_24,
                    label = "Delete",
                    tint = AutomationTheme.colors.text.destructive,
                    onClick = onDeleteClick,
                )
            }
        }
    }
}

@Composable
private fun OverflowRow(
    icon: Int,
    label: String,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = tint ?: AutomationTheme.colors.icons.primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(16.dp))
        Text(
            text = label,
            color = tint ?: AutomationTheme.colors.text.primary,
            fontSize = 14.sp,
        )
    }
}

/**
 * "Get content" through a chooser: file manager apps are offered beside the system picker, so a script can come from any
 * folder. The type is left open because many apps label a .txt file differently; [ScriptShareController] checks the file.
 */
private class PickAnyFile : ActivityResultContract<Unit, Uri?>() {
    override fun createIntent(context: Context, input: Unit): Intent {
        val pick = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra("android.content.extra.SHOW_ADVANCED", true)   // lists internal storage in the system picker
        return Intent.createChooser(pick, "Choose a script file")
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}
