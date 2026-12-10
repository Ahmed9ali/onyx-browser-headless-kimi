package com.onyx.browser.automation

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.onyx.browser.R
import com.onyx.browser.R.drawable

private val PRESET_FIELD_TYPES = listOf(
    "email", "emailMobile", "password", "confirmPassword", "fullName", "firstName",
    "lastName", "username", "phone", "message", "subject", "address",
    "city", "zip", "country", "countryCode", "dob", "dob2", "dobDay", "dobMonth", "dobYear",
    "company", "website", "jobTitle", "currency", "otp", "text",
)

@Composable
fun GroupDetailScreen(
    groupName: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val group = VaultRepository.groups.value.firstOrNull { it.name == groupName }
    val entries = group?.entries ?: emptyList()
    val unusedCount = group?.unusedCount ?: 0
    val usedCount = group?.usedCount ?: 0
    val groupType = group?.type ?: DataGroupType.RECURRING

    // State for "Add Specific Data" dialog
    var showAddDialog by remember { mutableStateOf(false) }
    var showGenerator by remember { mutableStateOf(false) }
    var selectedFieldType by remember { mutableStateOf("email") }
    var customFieldType by remember { mutableStateOf("") }
    var newEntryValuesText by remember { mutableStateOf("") }

    // State for "Edit Specific Entry" dialog
    var editingIndex by remember { mutableIntStateOf(-1) }
    var editingFieldType by remember { mutableStateOf("") }
    var editingValue by remember { mutableStateOf("") }
    var repeatCopiesText by remember { mutableStateOf("2") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AutomationTheme.colors.backgrounds.background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            
            // CLEAN APP BAR: Now shows group type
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
                        contentDescription = "Back",
                        tint = AutomationTheme.colors.icons.primary,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = groupName,
                        color = AutomationTheme.colors.text.primary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (groupType == DataGroupType.DEFAULT) "Default Group (Reusable)" else "Recurring Group (Consumable)",
                        color = AutomationTheme.colors.text.secondary,
                        fontSize = 12.sp
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                // Stats and Reset Action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "$unusedCount unused · $usedCount used (${entries.size} total)",
                        color = AutomationTheme.colors.text.secondary,
                        fontFamily = VarelaRound,
                        fontSize = 13.sp,
                    )

                    if (usedCount > 0) {
                        Text(
                            text = "Reset Used",
                            color = AutomationTheme.colors.brand.accentBlue,
                            fontFamily = VarelaRound,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clickable {
                                    VaultRepository.resetUsed(groupName)
                                    Toast.makeText(context, "All entries marked UNUSED", Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Add Data Button
                DdgSecondaryButton(
                    text = "+ Add Data to '$groupName'",
                    onClick = {
                        selectedFieldType = "email"
                        customFieldType = ""
                        newEntryValuesText = ""
                        showAddDialog = true
                    },
                )

                Spacer(Modifier.height(10.dp))

                // Generate random data for this group (email, phone, password, names, dob, country code...)
                DdgSecondaryButton(
                    text = "Generate data for '$groupName'",
                    onClick = { showGenerator = true },
                )

                Spacer(Modifier.height(20.dp))

                if (entries.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.automation_no_entries),
                            color = AutomationTheme.colors.text.secondary,
                            fontFamily = VarelaRound,
                            fontSize = 15.sp,
                        )
                    }
                } else {
                    entries.forEachIndexed { index, entry ->
                        DdgCard(
                            onClick = {
                                editingIndex = index
                                editingFieldType = entry.fieldType
                                editingValue = entry.value
                            },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "#${index + 1} · ${entry.fieldType.uppercase()}",
                                        color = AutomationTheme.colors.text.secondary,
                                        fontFamily = VarelaRound,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = entry.value,
                                        color = if (entry.used) AutomationTheme.colors.text.secondary else AutomationTheme.colors.text.primary,
                                        fontFamily = VarelaRound,
                                        fontSize = 15.sp,
                                        textDecoration = if (entry.used) TextDecoration.LineThrough else TextDecoration.None,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier.clickable {
                                        VaultRepository.toggleEntryUsed(groupName, index)
                                    },
                                ) {
                                    DdgStatusBadge(
                                        text = if (entry.used) "USED" else "UNUSED",
                                        isPositive = !entry.used,
                                    )
                                }
                                IconButton(
                                    onClick = { VaultRepository.deleteEntry(groupName, index) },
                                ) {
                                    Icon(
                                        painter = painterResource(drawable.ic_fire_24),
                                        contentDescription = stringResource(R.string.automation_delete),
                                        tint = AutomationTheme.colors.text.secondary,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }

        // MODAL 0: GENERATE RANDOM DATA (see DataGeneratorDialog.kt)
        if (showGenerator) {
            DataGeneratorDialog(
                groupName = groupName,
                onDismiss = { showGenerator = false },
                onGenerated = { n -> Toast.makeText(context, "Added $n entries", Toast.LENGTH_SHORT).show() },
            )
        }

        // MODAL 1: ADD SPECIFIC DATA
        if (showAddDialog) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .clickable { showAddDialog = false },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.92f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(AutomationTheme.colors.backgrounds.surface)
                        .clickable { }
                        .padding(20.dp),
                ) {
                    Text(
                        text = "Add Specific Data to '$groupName'",
                        color = AutomationTheme.colors.text.primary,
                        fontFamily = VarelaRound,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Select the field type (or type a custom one) and enter 1 or more values (1 per line).",
                        color = AutomationTheme.colors.text.secondary,
                        fontFamily = VarelaRound,
                        fontSize = 12.sp,
                    )

                    Spacer(Modifier.height(12.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PRESET_FIELD_TYPES.forEach { preset ->
                            val isSelected = selectedFieldType.equals(preset, ignoreCase = true) && customFieldType.isBlank()
                            val chipShape = RoundedCornerShape(10.dp)
                            Box(
                                modifier = Modifier
                                    .clip(chipShape)
                                    .background(
                                        if (isSelected) AutomationTheme.colors.brand.accentBlue else AutomationTheme.colors.backgrounds.background,
                                        chipShape,
                                    )
                                    .border(
                                        1.dp,
                                        if (isSelected) AutomationTheme.colors.brand.accentBlue else AutomationTheme.colors.text.secondary.copy(alpha = 0.25f),
                                        chipShape,
                                    )
                                    .clickable {
                                        selectedFieldType = preset
                                        customFieldType = ""
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    text = preset,
                                    color = if (isSelected) Color.White else AutomationTheme.colors.text.primary,
                                    fontFamily = VarelaRound,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    DdgTextField(
                        value = customFieldType,
                        onValueChange = { customFieldType = it },
                        label = "Or Custom Field Type (optional)",
                        placeholder = "Selected: $selectedFieldType",
                        singleLine = true,
                    )

                    Spacer(Modifier.height(10.dp))

                    DdgTextField(
                        value = newEntryValuesText,
                        onValueChange = { newEntryValuesText = it },
                        label = "Value(s) for ${customFieldType.ifBlank { selectedFieldType }} (1 per line)",
                        placeholder = "Enter value (or paste multiple lines)...",
                        singleLine = false,
                        modifier = Modifier.height(130.dp),
                    )

                    Spacer(Modifier.height(16.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DdgSecondaryButton(
                            text = stringResource(R.string.automation_cancel),
                            modifier = Modifier.weight(1f),
                            onClick = { showAddDialog = false },
                        )
                        DdgPrimaryButton(
                            text = stringResource(R.string.automation_save),
                            modifier = Modifier.weight(1f),
                            enabled = newEntryValuesText.trim().isNotEmpty(),
                            onClick = {
                                val finalType = customFieldType.trim().ifBlank { selectedFieldType }
                                VaultRepository.addSpecificEntries(
                                    groupName = groupName,
                                    fieldType = finalType,
                                    rawValues = newEntryValuesText,
                                )
                                showAddDialog = false
                            },
                        )
                    }
                }
            }
        }

        // MODAL 2: EDIT EXISTING ENTRY
        if (editingIndex >= 0 && editingIndex < entries.size) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .clickable { editingIndex = -1 },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.9f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(AutomationTheme.colors.backgrounds.surface)
                        .clickable { }
                        .padding(20.dp),
                ) {
                    Text(
                        text = "Edit Entry #${editingIndex + 1}",
                        color = AutomationTheme.colors.text.primary,
                        fontFamily = VarelaRound,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(12.dp))
                    DdgTextField(
                        value = editingFieldType,
                        onValueChange = { editingFieldType = it },
                        label = "Field Type (e.g. email, fullName, message)",
                        singleLine = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    DdgTextField(
                        value = editingValue,
                        onValueChange = { editingValue = it },
                        label = "Value",
                        singleLine = false,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "Use this value in several runs: adds extra copies right after this entry.",
                        color = AutomationTheme.colors.text.secondary,
                        fontFamily = VarelaRound,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DdgTextField(
                            value = repeatCopiesText,
                            onValueChange = { repeatCopiesText = it.filter { c -> c.isDigit() }.take(3) },
                            label = "Extra copies",
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        DdgSecondaryButton(
                            text = "Repeat",
                            modifier = Modifier.weight(1f),
                            enabled = (repeatCopiesText.toIntOrNull() ?: 0) > 0,
                            onClick = {
                                val n = VaultRepository.repeatEntry(groupName, editingIndex, repeatCopiesText.toIntOrNull() ?: 0)
                                Toast.makeText(context, "Added $n more cop${if (n == 1) "y" else "ies"}", Toast.LENGTH_SHORT).show()
                                editingIndex = -1
                            },
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DdgSecondaryButton(
                            text = stringResource(R.string.automation_cancel),
                            modifier = Modifier.weight(1f),
                            onClick = { editingIndex = -1 },
                        )
                        DdgPrimaryButton(
                            text = stringResource(R.string.automation_save),
                            modifier = Modifier.weight(1f),
                            enabled = editingValue.trim().isNotEmpty(),
                            onClick = {
                                VaultRepository.updateEntry(
                                    groupName = groupName,
                                    index = editingIndex,
                                    newFieldType = editingFieldType.trim().ifBlank { "text" },
                                    newValue = editingValue.trim(),
                                )
                                editingIndex = -1
                            },
                        )
                    }
                }
            }
        }
    }
}