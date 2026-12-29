package com.onyx.browser.profiles

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.web.UserAgentManager
import com.onyx.browser.web.UserAgentTemplate

class ProfilesActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProfileManager.init(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { ProfilesScreen(onClose = { finish() }) }
            }
        }
    }
}

@Composable
private fun ProfilesScreen(onClose: () -> Unit) {
    val allProfiles by ProfileManager.profiles.collectAsState()
    val profiles = allProfiles.filter { !it.automatic }
    var mode by remember { mutableStateOf(ProfileManager.newTabMode) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember { BrowserPreferences.getInstance(context) }
    var browserUaKey by remember { mutableStateOf(preferences.userAgentSpoofTemplate) }
    fun choose(value: String) { ProfileManager.newTabMode = value; mode = value }
    val current = ProfileManager.foregroundTabId?.let { ProfileManager.profileForTab(it) }
    var name by remember { mutableStateOf("") }
    var userAgent by remember { mutableStateOf("") }
    var spoof by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<BrowserProfile?>(null) }

    Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Profiles", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onClose) { Text("Done") }
        }
        if (!ProfileManager.supported) {
            Text("Your Android System WebView does not support separate profiles. Update it from the Play Store.")
            return@Column
        }
        Text("The tab you came from uses: ${when { current == null -> "the normal browser"; current.automatic -> "its own private session"; else -> current.name }}")
        Text("This setting applies to tabs you open from now on. Links opened from a tab stay in that tab's session.")
        Spacer(Modifier.height(12.dp))
        UserAgentMenu("Browser User-Agent", browserUaKey) { preferences.userAgentSpoofTemplate = it.key; browserUaKey = it.key }
        ChoiceRow("Separate session for every new tab", "Each new tab starts signed out", mode == ProfileManager.MODE_PER_TAB) { choose(ProfileManager.MODE_PER_TAB) }
        ChoiceRow("Normal browser", "New tabs share one login", mode == ProfileManager.MODE_SHARED) { choose(ProfileManager.MODE_SHARED) }
        profiles.forEach { p ->
            ChoiceRow(p.name, p.fingerprint?.let { "${it.gpuRenderer}, ${it.cores} cores, ${it.memory} GB" }, mode == p.id) { choose(p.id) }
            UserAgentMenu("User-Agent", keyOf(p.userAgent)) { ProfileManager.setUserAgent(p.id, valueOf(it)) }
            Row {
                TextButton(onClick = { ProfileManager.clearData(p.id) }) { Text("Clear cookies and data") }
                TextButton(onClick = { deleting = p }) { Text("Delete") }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        OutlinedTextField(name, { name = it }, label = { Text("New profile name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        UserAgentMenu("User-Agent", keyOf(userAgent)) { userAgent = valueOf(it) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Made-up device fingerprint (some sites flag this)", Modifier.weight(1f))
            Switch(spoof, { spoof = it })
        }
        Button(onClick = { ProfileManager.create(name, spoof, userAgent); name = ""; userAgent = "" }) { Text("Create profile") }
    }

    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${p.name}?") },
            text = { Text("Its cookies and site data are erased. Tabs still in this profile will reopen in the normal browser, so close them first.") },
            confirmButton = {
                TextButton(onClick = { ProfileManager.delete(p.id); mode = ProfileManager.newTabMode; deleting = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ChoiceRow(title: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Column {
            Text(title)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** A collapsed list of the built-in User-Agents, so nothing has to be typed. */
@Composable
private fun UserAgentMenu(label: String, selectedKey: String, onSelect: (UserAgentTemplate) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val templates = remember { UserAgentManager.getTemplates().filter { !it.isCustom } }
    val current = templates.firstOrNull { it.key == selectedKey }?.title ?: "Custom"
    Column {
        TextButton(onClick = { open = !open }) { Text("$label: $current " + if (open) "\u25B4" else "\u25BE") }
        if (open) templates.forEach { t -> ChoiceRow(t.title, t.category, t.key == selectedKey) { open = false; onSelect(t) } }
    }
}

/** A profile stores the User-Agent text; empty means the browser's own setting. */
private fun keyOf(userAgent: String): String =
    if (userAgent.isBlank()) UserAgentManager.KEY_DEFAULT
    else UserAgentManager.getTemplates().firstOrNull { it.userAgentString == userAgent }?.key ?: UserAgentManager.KEY_CUSTOM

private fun valueOf(template: UserAgentTemplate): String =
    if (template.key == UserAgentManager.KEY_DEFAULT) "" else template.userAgentString
