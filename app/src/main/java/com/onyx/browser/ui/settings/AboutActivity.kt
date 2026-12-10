package com.onyx.browser.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.onyx.browser.R
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.components.AppTopBar
import com.onyx.browser.ui.components.CardContainer
import com.onyx.browser.ui.components.ExpressiveGroupSurface
import com.onyx.browser.ui.components.ExpressiveSectionHeader
import com.onyx.browser.ui.components.PreferenceItem
import com.onyx.browser.ui.theme.AccentColorManager
import com.onyx.browser.ui.theme.OnyxTheme
import com.onyx.browser.update.AppUpdateManager
import com.onyx.browser.update.AppUpdatePromptHelper
import com.onyx.browser.update.UpdateCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AboutActivity : AppCompatActivity() {

    private var isCheckingUpdate by mutableStateOf(false)
    private var updateStatusText by mutableStateOf("")

    private var versionBadgeText by mutableStateOf("")
    private var versionFullText by mutableStateOf("")
    private var buildTypeText by mutableStateOf("")
    private var osVersionText by mutableStateOf("")
    private var deviceModelText by mutableStateOf("")
    private var webViewVersionText by mutableStateOf("")
    private var webViewPackageText by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        AccentColorManager.applyThemeOverlay(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val prefs = BrowserPreferences.getInstance(this)
        updateStatusText = getString(R.string.check_for_updates_desc)
        loadAppAndSystemInfo()

        setContent {
            val isDark = when (prefs.themeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            OnyxTheme(darkTheme = isDark, isAmoled = false) {
                AboutScreen(
                    onBackClick = { finish() },
                    versionBadge = versionBadgeText,
                    versionFull = versionFullText,
                    buildType = buildTypeText,
                    packageNameText = packageName,
                    osVersion = osVersionText,
                    deviceModel = deviceModelText,
                    webViewVersion = webViewVersionText,
                    webViewPackage = webViewPackageText,
                    updateStatus = updateStatusText,
                    isCheckingUpdate = isCheckingUpdate,
                    onCopyVersion = {
                        copyToClipboard(getString(R.string.about_app_version), versionFullText)
                    },
                    onCopyPackageName = {
                        copyToClipboard(getString(R.string.about_package_name), packageName)
                    },
                    onCopyOsInfo = {
                        copyToClipboard(getString(R.string.about_os_version), "$osVersionText • $deviceModelText")
                    },
                    onCopyWebViewInfo = {
                        copyToClipboard(getString(R.string.about_webview_version), "$webViewVersionText ($webViewPackageText)")
                    },
                    onCheckUpdatesClick = {
                        performUpdateCheck(manual = true)
                    },
                    onContactDeveloperClick = {
                        openUrl("https://t.me/abidhasansojib")
                    },
                    onReportBugClick = {
                        openUrl("https://github.com/abidhasansojib/onyx-browser/issues")
                    }
                )
            }
        }

        // Automatically perform a non-blocking update check on screen launch
        performUpdateCheck(manual = false)
    }

    override fun onResume() {
        super.onResume()
        AppUpdatePromptHelper.handleResumeInstall(this)
    }

    private fun loadAppAndSystemInfo() {
        val versionName = AppUpdateManager.getInstalledVersionName(this)
        val packageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
        } catch (_: Exception) {
            null
        }

        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo?.longVersionCode ?: 1L
        } else {
            @Suppress("DEPRECATION")
            packageInfo?.versionCode?.toLong() ?: 1L
        }

        versionBadgeText = "v$versionName"
        versionFullText = "$versionName (Build $versionCode)"

        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "Universal"
        val buildType = if (AppUpdateManager.isPrerelease(this)) "Prerelease" else "Release"
        buildTypeText = "$buildType • $abi"

        osVersionText = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        deviceModelText = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

        val webViewPackage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WebView.getCurrentWebViewPackage()
        } else {
            null
        }

        webViewVersionText = webViewPackage?.versionName ?: run {
            try {
                packageManager.getPackageInfo("com.google.android.webview", 0).versionName ?: "Unknown"
            } catch (_: Exception) {
                try {
                    packageManager.getPackageInfo("com.android.chrome", 0).versionName ?: "Unknown"
                } catch (_: Exception) {
                    "Unknown"
                }
            }
        }
        webViewPackageText = webViewPackage?.packageName ?: "Android System WebView"
    }

    private fun performUpdateCheck(manual: Boolean) {
        if (isCheckingUpdate) return
        isCheckingUpdate = true
        updateStatusText = getString(R.string.checking_for_updates)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                AppUpdateManager.checkForUpdate(this@AboutActivity)
            }

            withContext(Dispatchers.Main) {
                isCheckingUpdate = false

                when (result) {
                    is UpdateCheckResult.Available -> {
                        updateStatusText = "${getString(R.string.update_available)} (${result.updateInfo.tagName})"
                        AppUpdatePromptHelper.showUpdateAvailableDialog(this@AboutActivity, result.updateInfo)
                    }
                    is UpdateCheckResult.UpToDate -> {
                        updateStatusText = getString(R.string.app_up_to_date)
                        if (manual) {
                            MaterialAlertDialogBuilder(this@AboutActivity)
                                .setTitle(R.string.app_up_to_date)
                                .setMessage(getString(R.string.app_up_to_date_desc, "v${result.currentVersion}"))
                                .setPositiveButton(android.R.string.ok, null)
                                .show()
                        }
                    }
                    is UpdateCheckResult.RateLimited -> {
                        updateStatusText = "Check limit reached"
                        if (manual) {
                            MaterialAlertDialogBuilder(this@AboutActivity)
                                .setTitle("Update Check")
                                .setMessage(result.message)
                                .setPositiveButton(R.string.view_on_github) { _, _ ->
                                    openUrl("https://github.com/abidhasansojib/onyx-browser/releases")
                                }
                                .setNegativeButton(R.string.cancel, null)
                                .show()
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        updateStatusText = getString(R.string.check_for_updates_desc)
                        if (manual) {
                            Toast.makeText(this@AboutActivity, result.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(this, getString(R.string.copied_to_clipboard, label), Toast.LENGTH_SHORT).show()
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open link: $url", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun AboutScreen(
    onBackClick: () -> Unit,
    versionBadge: String,
    versionFull: String,
    buildType: String,
    packageNameText: String,
    osVersion: String,
    deviceModel: String,
    webViewVersion: String,
    webViewPackage: String,
    updateStatus: String,
    isCheckingUpdate: Boolean,
    onCopyVersion: () -> Unit,
    onCopyPackageName: () -> Unit,
    onCopyOsInfo: () -> Unit,
    onCopyWebViewInfo: () -> Unit,
    onCheckUpdatesClick: () -> Unit,
    onContactDeveloperClick: () -> Unit,
    onReportBugClick: () -> Unit
) {
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            AppTopBar(
                title = stringResource(R.string.about_title),
                subtitle = "Engine, build & community info",
                onBackClick = onBackClick
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(bottom = 32.dp)
        ) {
            // Material 3 Expressive Hero Header Card
            CardContainer {
                ExpressiveGroupSurface {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Surface(
                            modifier = Modifier.size(72.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_shield),
                                    contentDescription = stringResource(R.string.app_name),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(40.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.about_app_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(14.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primary
                            ) {
                                Text(
                                    text = versionBadge,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = buildType,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }
            }

            ExpressiveSectionHeader(
                title = stringResource(R.string.about_section_info),
                icon = Icons.Default.Info
            )
            CardContainer {
                PreferenceItem(
                    title = stringResource(R.string.about_app_version),
                    subtitle = "$versionFull • $buildType",
                    icon = Icons.Default.Info,
                    showChevron = false,
                    onClick = onCopyVersion,
                    trailingContent = {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                PreferenceItem(
                    title = stringResource(R.string.about_package_name),
                    subtitle = packageNameText,
                    icon = Icons.Default.Code,
                    showChevron = false,
                    onClick = onCopyPackageName,
                    trailingContent = {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                PreferenceItem(
                    title = stringResource(R.string.about_os_version),
                    subtitle = "$osVersion • $deviceModel",
                    icon = Icons.Default.Android,
                    showChevron = false,
                    onClick = onCopyOsInfo,
                    trailingContent = {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                PreferenceItem(
                    title = stringResource(R.string.about_webview_version),
                    subtitle = "$webViewVersion ($webViewPackage)",
                    icon = Icons.Default.Language,
                    showChevron = false,
                    onClick = onCopyWebViewInfo,
                    trailingContent = {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                PreferenceItem(
                    title = stringResource(R.string.check_for_updates),
                    subtitle = updateStatus,
                    icon = Icons.Default.SystemUpdate,
                    onClick = onCheckUpdatesClick,
                    trailingContent = if (isCheckingUpdate) {
                        {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.5.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    } else null
                )
            }

            ExpressiveSectionHeader(
                title = stringResource(R.string.about_section_support),
                icon = Icons.Default.Forum
            )
            CardContainer {
                PreferenceItem(
                    title = stringResource(R.string.about_contact_dev),
                    subtitle = stringResource(R.string.about_contact_dev_desc),
                    icon = Icons.Default.Forum,
                    onClick = onContactDeveloperClick
                )

                PreferenceItem(
                    title = stringResource(R.string.about_report_bug),
                    subtitle = stringResource(R.string.about_report_bug_desc),
                    icon = Icons.Default.BugReport,
                    onClick = onReportBugClick
                )
            }
        }
    }
}
