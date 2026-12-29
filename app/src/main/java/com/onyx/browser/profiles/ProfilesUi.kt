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
import kotlinx.coroutines.launch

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
    val profiles by ProfileManager.profiles.collectAsState()
    var mode by remember { mutableStateOf(ProfileManager.newTabMode) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    fun choose(value: String) { ProfileManager.newTabMode = value; mode = value }
    val current = ProfileManager.foregroundTabId?.let { ProfileManager.profileForTab(it) }
    var name by remember { mutableStateOf("") }
    var userAgent by remember { mutableStateOf("") }
    var spoof by remember { mutableStateOf(true) }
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
        Text("The tab you came from uses: ${current?.name ?: "the normal browser"}")
        Text("This setting applies to tabs you open from now on. Links opened from a tab stay in that tab's session.")
        Spacer(Modifier.height(12.dp))
        ChoiceRow("Separate session for every new tab", "Each new tab starts signed out", mode == ProfileManager.MODE_PER_TAB) { choose(ProfileManager.MODE_PER_TAB) }
        ChoiceRow("Normal browser", "New tabs share one login", mode == ProfileManager.MODE_SHARED) { choose(ProfileManager.MODE_SHARED) }
        profiles.forEach { p ->
            ChoiceRow(p.name, p.fingerprint?.let { "${it.gpuRenderer}, ${it.cores} cores, ${it.memory} GB" }, mode == p.id) { choose(p.id) }
            Row {
                TextButton(onClick = { ProfileManager.clearData(p.id) }) { Text("Clear cookies and data") }
                TextButton(onClick = { deleting = p }) { Text("Delete") }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        OutlinedTextField(name, { name = it }, label = { Text("New profile name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(userAgent, { userAgent = it }, label = { Text("User-Agent (empty = browser default)") }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Give it its own fingerprint", Modifier.weight(1f))
            Switch(spoof, { spoof = it })
        }
        Button(onClick = { ProfileManager.create(name, spoof, userAgent); name = ""; userAgent = "" }) { Text("Create profile") }
        TextButton(onClick = {
            scope.launch {
                val dao = com.onyx.browser.data.local.AppDatabase.getInstance(context.applicationContext).tabDao()
                val ids = (dao.getAllNormalTabs() + dao.getArchivedNormalTabs()).map { it.id }.toSet()
                ProfileManager.deleteUnusedTabSessions(ids)
            }
        }) { Text("Erase sessions of closed tabs") }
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

/** Which identity a background run uses; null = a throw-away profile that is erased afterwards. */
@Composable
fun SessionProfilePicker(selected: String?, onSelect: (String?) -> Unit) {
    val profiles by ProfileManager.profiles.collectAsState()
    Column {
        Text("Background run profile", style = MaterialTheme.typography.labelMedium)
        ChoiceRow("Temporary (erased after the run)", null, selected == null) { onSelect(null) }
        profiles.forEach { p -> ChoiceRow(p.name, null, selected == p.id) { onSelect(p.id) } }
    }
}
