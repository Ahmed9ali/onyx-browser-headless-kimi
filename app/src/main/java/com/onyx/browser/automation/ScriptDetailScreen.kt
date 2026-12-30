package com.onyx.browser.automation

import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import com.onyx.browser.R.drawable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToInt

private const val TAG = "ScriptDetailScreen"

@Composable
fun ScriptDetailScreen(
    scriptId: String,
    onBack: () -> Unit,
) {
    val originalScript: AutomationScript? = AutomationScriptRepository.getScript(scriptId)

    if (originalScript == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    var scriptName by remember(scriptId) { mutableStateOf(originalScript.name) }
    // a script that has no data groups yet gets the groups its fields need already ticked (one per pool)
    var selectedGroups by remember(scriptId) {
        mutableStateOf(
            DataGroupSuggester.complete(originalScript.steps, VaultRepository.getRecurringGroups(), originalScript.groupNames, originalScript.knownGroups).toSet(),
        )
    }
    var showOtherGroups by remember(scriptId) { mutableStateOf(false) }
    var selectedDefaultGroup by remember(scriptId) {
        mutableStateOf(originalScript.defaultGroupName.takeIf { VaultRepository.getGroup(it) != null }.orEmpty())
    }
    var humanize by remember(scriptId) { mutableStateOf(originalScript.humanize) }
    var steps by remember(scriptId) { mutableStateOf(originalScript.steps) }

    var showAddStepDialog by remember { mutableStateOf(false) }
    var showNameDialog by remember { mutableStateOf(false) }
    var stepToEdit by remember { mutableStateOf<RecordedStep?>(null) }
    var showWaitDialog by remember { mutableStateOf(false) }
    var waitInput by remember { mutableStateOf("2") }
    // Loop dialog (add / edit)
    var showLoopDialog by remember { mutableStateOf(false) }
    var loopEditId by remember { mutableStateOf<String?>(null) }
    var loopFromIn by remember { mutableStateOf("1") }
    var loopToIn by remember { mutableStateOf("1") }
    var loopTimesIn by remember { mutableStateOf("5") }
    var waitEditId by remember { mutableStateOf<String?>(null) }   // a Wait step whose time is being changed
    var loopWaitIn by remember { mutableStateOf("0") }
    // Choice step editor
    var choiceOptionIn by remember { mutableStateOf("") }
    var popupTextIn by remember { mutableStateOf("") }
    var choiceKeyIn by remember { mutableStateOf("") }

    // ---- Drag state ----
    var draggedItemId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var dropTargetId by remember { mutableStateOf<String?>(null) }
    var fingerWindowY by remember { mutableFloatStateOf(0f) }
    var startFingerWindowY by remember { mutableFloatStateOf(0f) }
    var scrollContainerTop by remember { mutableFloatStateOf(0f) }
    var scrollContainerHeight by remember { mutableFloatStateOf(0f) }

    // Non-reactive: onGloballyPositioned would churn stateMapOf on every scroll frame.
    val stepRects = remember { mutableMapOf<String, Rect>() }

    val scrollState = rememberScrollState()
    val density = LocalDensity.current

    // Auto-scroll + drop-target update loop. Runs while a drag is active.
    LaunchedEffect(draggedItemId) {
        if (draggedItemId == null) return@LaunchedEffect
        Log.d(TAG, "Drag started: $draggedItemId")

        val thresholdPx = with(density) { 100.dp.toPx() }
        val scrollStepPx = with(density) { 20.dp.toPx() }

        while (isActive && draggedItemId != null) {
            val relativeY = fingerWindowY - scrollContainerTop

            if (relativeY < thresholdPx) {
                val scrolled = scrollState.scrollBy(-scrollStepPx)
                if (scrolled != 0f) {
                    dragOffset -= scrolled
                    Log.d(TAG, "Auto-scroll UP by $scrolled dragOffset=$dragOffset")
                }
            } else if (relativeY > scrollContainerHeight - thresholdPx) {
                val scrolled = scrollState.scrollBy(scrollStepPx)
                if (scrolled != 0f) {
                    dragOffset += scrolled
                    Log.d(TAG, "Auto-scroll DOWN by $scrolled dragOffset=$dragOffset")
                }
            }

            // Find which step the finger is currently over.
            val target = stepRects.entries
                .firstOrNull { (id, rect) ->
                    id != draggedItemId && fingerWindowY in rect.top..rect.bottom
                }?.key

            if (target != null) {
                if (target != dropTargetId) {
                    dropTargetId = target
                    Log.d(TAG, "Drop target -> $target")
                }
            } else {
                // Finger is not over a step. Snap drop target to the nearest boundary.
                val rects = stepRects.filterKeys { it != draggedItemId }.values
                if (rects.isNotEmpty()) {
                    val minTop = rects.minOf { it.top }
                    val maxBottom = rects.maxOf { it.bottom }
                    if (fingerWindowY < minTop) {
                        val firstId = steps.firstOrNull { it.id != draggedItemId }?.id
                        if (firstId != null && dropTargetId != firstId) {
                            dropTargetId = firstId
                            Log.d(TAG, "Finger above steps -> drop target = top")
                        }
                    } else if (fingerWindowY > maxBottom) {
                        val lastId = steps.lastOrNull { it.id != draggedItemId }?.id
                        if (lastId != null && dropTargetId != lastId) {
                            dropTargetId = lastId
                            Log.d(TAG, "Finger below steps -> drop target = bottom")
                        }
                    }
                }
            }
            delay(16)
        }
        Log.d(TAG, "Drag loop ended")
    }

    val recurringGroups = VaultRepository.getRecurringGroups()
    val defaultGroups = VaultRepository.getDefaultGroups()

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
                    contentDescription = "Back",
                    tint = AutomationTheme.colors.icons.primary,
                )
            }
            Text(
                text = scriptName,
                color = AutomationTheme.colors.text.primary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { showNameDialog = true }) {
                Icon(
                    painter = painterResource(drawable.ic_edit_24),
                    contentDescription = "Edit Name",
                    tint = AutomationTheme.colors.icons.primary,
                )
            }
        }

        // Single scroll container for the whole page (Column + verticalScroll).
        // Using Column instead of LazyColumn guarantees the dragged item is never disposed.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onGloballyPositioned { coords ->
                    scrollContainerTop = coords.positionInWindow().y
                    scrollContainerHeight = coords.size.height.toFloat()
                }
                .verticalScroll(scrollState)
                .padding(16.dp),
        ) {
            // ---- Recurring Data ----
            Text(
                "Recurring Data (Emails, Phones)",
                color = AutomationTheme.colors.text.primary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Select multiple pools. Engine picks 1-by-1 across them.",
                color = AutomationTheme.colors.text.secondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            DdgCard {
                if (recurringGroups.isEmpty()) {
                    Text("No Recurring groups available.", color = Color.Red, fontSize = 13.sp)
                } else {
                    val relevantNames = remember(steps, recurringGroups) { DataGroupSuggester.relevant(steps, recurringGroups) }
                    // the groups the script needs (and any that is ticked) stay in view; the rest sit in a collapsible section. A script of
                    // only clicks and choices needs none, so all of them are tucked away.
                    val needsNone = DataGroupSuggester.neededPools(steps).isEmpty()
                    val inView = recurringGroups.filter { selectedGroups.contains(it.name) || it.name in relevantNames }
                    val tucked = recurringGroups.filter { it !in inView }
                    val groupRow: @Composable (VaultGroup) -> Unit = { group ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedGroups = if (selectedGroups.contains(group.name))
                                        selectedGroups - group.name
                                    else
                                        selectedGroups + group.name
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = selectedGroups.contains(group.name),
                                onCheckedChange = { checked ->
                                    selectedGroups = if (checked)
                                        selectedGroups + group.name
                                    else
                                        selectedGroups - group.name
                                },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = AutomationTheme.colors.brand.accentBlue,
                                ),
                            )
                            Text(group.name, fontFamily = VarelaRound, fontSize = 14.sp)
                        }
                    }
                    if (needsNone && inView.isEmpty()) Text("This script needs no data.", color = AutomationTheme.colors.text.secondary, fontSize = 13.sp)
                    inView.forEach { groupRow(it) }
                    if (tucked.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showOtherGroups = !showOtherGroups }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Other data groups (${tucked.size})",
                                color = AutomationTheme.colors.text.secondary,
                                fontFamily = VarelaRound,
                                fontSize = 14.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Text(if (showOtherGroups) "▴" else "▾", color = AutomationTheme.colors.text.secondary, fontSize = 16.sp)
                        }
                        if (showOtherGroups) tucked.forEach { groupRow(it) }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))

            // ---- Default Data ----
            Text(
                "Default Data (Password, DOB)",
                color = AutomationTheme.colors.text.primary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Reusable data that never runs out.",
                color = AutomationTheme.colors.text.secondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            DdgCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedDefaultGroup = "" }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedDefaultGroup.isBlank(),
                        onClick = { selectedDefaultGroup = "" },
                    )
                    Text(
                        "None",
                        fontFamily = VarelaRound,
                        fontSize = 14.sp,
                        color = AutomationTheme.colors.text.secondary,
                    )
                }
                defaultGroups.forEach { group ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedDefaultGroup = group.name }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selectedDefaultGroup == group.name,
                            onClick = { selectedDefaultGroup = group.name },
                        )
                        Text(group.name, fontFamily = VarelaRound, fontSize = 14.sp)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))

            // ---- Humanize + section title ----
            DdgSwitchRow(
                title = "Humanize Behavior",
                subtitle = "Random small waits, letter-by-letter typing.",
                checked = humanize,
                onCheckedChange = { humanize = it },
            )
            Spacer(Modifier.height(24.dp))
            Text(
                "Web Skeleton Steps",
                color = AutomationTheme.colors.text.primary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Long-press the handle ☰ to drag and reorder",
                color = AutomationTheme.colors.text.secondary,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))

            // ---- Steps (plain Column children — never disposed) ----
            steps.forEachIndexed { index, step ->
                val isDragging = draggedItemId == step.id
                val isDropTarget = dropTargetId == step.id && draggedItemId != step.id

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .offset { IntOffset(0, if (isDragging) dragOffset.roundToInt() else 0) }
                        .zIndex(if (isDragging) 1f else 0f)
                        .onGloballyPositioned { coords ->
                            val pos = coords.positionInWindow()
                            stepRects[step.id] = Rect(
                                left = pos.x,
                                top = pos.y,
                                right = pos.x + coords.size.width,
                                bottom = pos.y + coords.size.height,
                            )
                        },
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isDropTarget)
                            AutomationTheme.colors.brand.accentBlue.copy(alpha = 0.1f)
                        else
                            AutomationTheme.colors.backgrounds.surface,
                        border = if (isDropTarget)
                            BorderStroke(2.dp, AutomationTheme.colors.brand.accentBlue)
                        else null,
                        shadowElevation = if (isDragging) 8.dp else 0.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (isDragging) 0.9f else 1f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    choiceOptionIn = step.buttonLabel
                                    choiceKeyIn = step.dataKey
                                    popupTextIn = step.dialogAnswer.removePrefix("text:")
                                    stepToEdit = step
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .background(
                                        AutomationTheme.colors.brand.accentBlue.copy(alpha = 0.15f),
                                        CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "${index + 1}",
                                    color = AutomationTheme.colors.brand.accentBlue,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                )
                            }

                            Spacer(Modifier.width(16.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (step.isLoop) loopLabel(step, steps) else step.displayLabel,
                                    color = AutomationTheme.colors.text.primary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    stepSubtitle(step),
                                    color = AutomationTheme.colors.text.secondary,
                                    fontSize = 12.sp,
                                )
                            }

                            // Drag handle — long-press to start dragging.
                            var handleWindowY by remember(step.id) { mutableFloatStateOf(0f) }
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .onGloballyPositioned { coords ->
                                        handleWindowY = coords.positionInWindow().y
                                    }
                                    .pointerInput(step.id) {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = { offset ->
                                                startFingerWindowY = handleWindowY + offset.y
                                                fingerWindowY = startFingerWindowY
                                                draggedItemId = step.id
                                                dragOffset = 0f
                                                dropTargetId = step.id
                                                Log.d(TAG, "Drag START: ${step.displayLabel} (id=${step.id})")
                                            },
                                            onDrag = { change, amount ->
                                                change.consume()
                                                dragOffset += amount.y
                                                fingerWindowY += amount.y
                                            },
                                            onDragEnd = {
                                                Log.d(TAG, "Drag END: from=${step.id} to=${dropTargetId}")
                                                val fromIdx = steps.indexOfFirst { it.id == step.id }
                                                val toIdx = steps.indexOfFirst { it.id == dropTargetId }
                                                if (fromIdx != -1 && toIdx != -1 && fromIdx != toIdx) {
                                                    val mutable = steps.toMutableList()
                                                    val item = mutable.removeAt(fromIdx)
                                                    val safeToIdx = toIdx.coerceIn(0, mutable.size)
                                                    mutable.add(safeToIdx, item)
                                                    steps = mutable.mapIndexed { i, s ->
                                                        s.copy(sequenceIndex = i + 1)
                                                    }
                                                    Log.d(TAG, "Reordered: $fromIdx -> $safeToIdx")
                                                }
                                                draggedItemId = null
                                                dragOffset = 0f
                                                dropTargetId = null
                                            },
                                            onDragCancel = {
                                                Log.d(TAG, "Drag CANCEL")
                                                draggedItemId = null
                                                dragOffset = 0f
                                                dropTargetId = null
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(drawable.ic_menu_hamburger_24),
                                    contentDescription = "Drag",
                                    tint = AutomationTheme.colors.text.secondary.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                }
            }

            // ---- Footer ----
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { showAddStepDialog = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AutomationTheme.colors.backgrounds.surface,
                ),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, AutomationTheme.colors.backgrounds.surface),
            ) {
                Icon(
                    painterResource(drawable.ic_add_24),
                    contentDescription = null,
                    tint = AutomationTheme.colors.brand.accentBlue,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Add Step / Function",
                    color = AutomationTheme.colors.brand.accentBlue,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(24.dp))
            DdgPrimaryButton(
                text = "Save Script",
                onClick = {
                    val updated = originalScript.copy(
                        name = scriptName,
                        groupNames = selectedGroups.toList(),
                        knownGroups = VaultRepository.getRecurringGroups().map { it.name },
                        defaultGroupName = selectedDefaultGroup,
                        humanize = humanize,
                        steps = steps,
                    )
                    AutomationScriptRepository.saveScript(updated)
                    onBack()
                },
            )
            Spacer(Modifier.height(24.dp))
        }
    }

    // Rename Dialog
    if (showNameDialog) {
        InAppInputDialog(
            title = "Script Name",
            value = scriptName,
            onValueChange = { scriptName = it },
            confirmLabel = "OK",
            cancelLabel = "Cancel",
            onConfirm = { showNameDialog = false },
            onDismiss = { showNameDialog = false },
        )
    }

    // Wait Dialog
    if (showWaitDialog) {
        InAppInputDialog(
            title = "Wait Time (seconds)",
            value = waitInput,
            onValueChange = { waitInput = it.filter { c -> c.isDigit() }.take(3) },
            confirmLabel = if (waitEditId != null) "Save" else "Add",
            cancelLabel = "Cancel",
            onConfirm = {
                val secs = (waitInput.toLongOrNull() ?: 2L).coerceIn(1L, 300L)
                val editId = waitEditId
                if (editId != null) {
                    steps = steps.map { if (it.id == editId) it.copy(waitMs = secs * 1000, displayLabel = "Wait ${secs}s") else it }
                } else {
                    steps = steps + RecordedStep(
                        sequenceIndex = steps.size + 1,
                        kind = StepKind.Wait,
                        waitMs = secs * 1000,
                        displayLabel = "Wait ${secs}s",
                    )
                }
                waitEditId = null
                showWaitDialog = false
                showAddStepDialog = false
            },
            onDismiss = { waitEditId = null; showWaitDialog = false },
        )
    }

    // Add Step Dialog (uses its own LazyColumn inside a Dialog — no nested-scroll conflict)
    if (showAddStepDialog) {
        Dialog(onDismissRequest = { showAddStepDialog = false }) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.85f),
                shape = RoundedCornerShape(
                    topStart = 24.dp,
                    topEnd = 24.dp,
                    bottomStart = 24.dp,
                    bottomEnd = 24.dp,
                ),
                color = AutomationTheme.colors.backgrounds.surface,
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Add to Script",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = VarelaRound,
                        )
                        IconButton(onClick = { showAddStepDialog = false }) {
                            Text(
                                "✕",
                                fontSize = 20.sp,
                                color = AutomationTheme.colors.text.secondary,
                            )
                        }
                    }

                    Text(
                        "Actions",
                        fontFamily = VarelaRound,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 20.dp),
                        color = AutomationTheme.colors.text.secondary,
                    )
                    Spacer(Modifier.height(12.dp))

                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ActionCard(
                                title = "Wait",
                                icon = "⏳",
                                modifier = Modifier.weight(1f),
                            ) {
                                waitInput = "2"
                                showAddStepDialog = false
                                showWaitDialog = true
                            }
                            ActionCard(
                                title = "CAPTCHA",
                                icon = "🛡️",
                                modifier = Modifier.weight(1f),
                            ) {
                                steps = steps + RecordedStep(
                                    sequenceIndex = steps.size + 1,
                                    kind = StepKind.CaptchaWait,
                                    displayLabel = "Wait CAPTCHA",
                                )
                                showAddStepDialog = false
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            ActionCard(
                                title = "Refresh Page",
                                icon = "🔄",
                                modifier = Modifier.weight(1f),
                            ) {
                                steps = steps + RecordedStep(
                                    sequenceIndex = steps.size + 1,
                                    kind = StepKind.RefreshPage,
                                    displayLabel = "Refresh Page",
                                )
                                showAddStepDialog = false
                            }
                            ActionCard(
                                title = "Clear Site Data (new user)",
                                icon = "🧹",
                                modifier = Modifier.weight(1f),
                            ) {
                                steps = steps + RecordedStep(
                                    sequenceIndex = steps.size + 1,
                                    kind = StepKind.DeleteCookies,
                                    fieldType = "delete_tab",
                                    displayLabel = "Delete Tab Data",
                                )
                                showAddStepDialog = false
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ActionCard(
                            title = "Start Loop",
                            icon = "🔁",
                            modifier = Modifier.weight(1f),
                        ) {
                            loopEditId = null
                            loopTimesIn = "5"
                            showAddStepDialog = false
                            showLoopDialog = true
                        }
                        ActionCard(
                            title = "End Loop",
                            icon = "⏹",
                            modifier = Modifier.weight(1f),
                        ) {
                            steps = steps + RecordedStep(
                                sequenceIndex = steps.size + 1,
                                kind = StepKind.LoopEnd,
                                displayLabel = "End Loop",
                            )
                            showAddStepDialog = false
                        }
                    }

                    Spacer(Modifier.height(24.dp))

                    Text(
                        "Web Fields",
                        fontFamily = VarelaRound,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 20.dp),
                        color = AutomationTheme.colors.text.secondary,
                    )
                    Spacer(Modifier.height(8.dp))

                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp),
                        contentPadding = PaddingValues(bottom = 20.dp),
                    ) {
                        items(items = FieldTypeMapper.assignOptions.filter { it.canonical != FieldTypeMapper.CLICK_ONLY }) { opt ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        steps = steps + RecordedStep(
                                            sequenceIndex = steps.size + 1,
                                            kind = StepKind.Field,
                                            fieldType = opt.canonical,
                                            displayLabel = FieldTypeMapper.fieldRowLabel(opt.canonical, ""),
                                        )
                                        showAddStepDialog = false
                                    }
                                    .padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .background(
                                            AutomationTheme.colors.backgrounds.background,
                                            CircleShape,
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        opt.canonical.take(1).uppercase(),
                                        fontWeight = FontWeight.Bold,
                                        color = AutomationTheme.colors.brand.accentBlue,
                                    )
                                }
                                Spacer(Modifier.width(16.dp))
                                Text(
                                    opt.label,
                                    fontFamily = VarelaRound,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            HorizontalDivider(
                                color = AutomationTheme.colors.backgrounds.background,
                                thickness = 1.dp,
                            )
                        }
                    }
                }
            }
        }
    }

    // Start Loop dialog: how many times the block between Start Loop and End Loop runs
    if (showLoopDialog) {
        InAppInputDialog(
            title = "Run the loop how many times?",
            value = loopTimesIn,
            onValueChange = { loopTimesIn = it.filter { c -> c.isDigit() }.take(3) },
            confirmLabel = if (loopEditId == null) "Add" else "Save",
            cancelLabel = "Cancel",
            onConfirm = {
                val times = (loopTimesIn.toIntOrNull() ?: 2).coerceIn(1, 999)
                val editId = loopEditId
                if (editId != null) {
                    steps = steps.map { if (it.id == editId) it.copy(loopTimes = times, displayLabel = "Start Loop x$times") else it }
                } else {
                    steps = steps + RecordedStep(
                        sequenceIndex = steps.size + 1,
                        kind = StepKind.LoopStart,
                        loopTimes = times,
                        displayLabel = "Start Loop x$times",
                    )
                }
                showLoopDialog = false
                showAddStepDialog = false
                stepToEdit = null
            },
            onDismiss = { showLoopDialog = false },
        )
    }

    // Step Options Dialog
    stepToEdit?.let { step ->
        Dialog(onDismissRequest = { stepToEdit = null }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = AutomationTheme.colors.backgrounds.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(step.displayLabel, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text(
                        "${step.kind.name} Step",
                        color = AutomationTheme.colors.text.secondary,
                        fontSize = 14.sp,
                    )
                    if (step.kind == StepKind.Wait) {
                        Spacer(Modifier.height(16.dp))
                        DdgPrimaryButton(
                            text = "Change wait time",
                            onClick = {
                                waitEditId = step.id
                                waitInput = (step.waitMs / 1000L).coerceAtLeast(1L).toString()
                                stepToEdit = null
                                showWaitDialog = true
                            },
                        )
                    }
                    if (step.kind == StepKind.LoopStart) {
                        Spacer(Modifier.height(16.dp))
                        DdgPrimaryButton(
                            text = "Change number of times",
                            onClick = {
                                loopEditId = step.id
                                loopTimesIn = step.loopTimes.toString()
                                stepToEdit = null
                                showLoopDialog = true
                            },
                        )
                    }
                    if (step.kind == StepKind.Field && step.fieldType == "choice") {
                        Spacer(Modifier.height(16.dp))
                        Text("Option to pick", color = AutomationTheme.colors.text.secondary, fontSize = 12.sp)
                        LoopTextField("Fixed option text", choiceOptionIn) { choiceOptionIn = it }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Or take the option from My Data: type the data field name (e.g. expertise). Leave empty to always pick the fixed option.",
                            color = AutomationTheme.colors.text.secondary, fontSize = 12.sp,
                        )
                        LoopTextField("My Data field name (optional)", choiceKeyIn) { choiceKeyIn = it }
                        Spacer(Modifier.height(8.dp))
                        DdgPrimaryButton(
                            text = "Save option",
                            onClick = {
                                steps = steps.map {
                                    if (it.id == step.id) it.copy(buttonLabel = choiceOptionIn.trim(), dataKey = choiceKeyIn.trim()) else it
                                }
                                stepToEdit = null
                            },
                        )
                    }
                    // the step opened a page popup with an input box (prompt): what the replay types into it
                    if (step.dialogAnswer.startsWith("text:")) {
                        Spacer(Modifier.height(16.dp))
                        Text("Text to type into the popup", color = AutomationTheme.colors.text.secondary, fontSize = 12.sp)
                        LoopTextField("Popup text", popupTextIn) { popupTextIn = it }
                        Spacer(Modifier.height(8.dp))
                        DdgPrimaryButton(
                            text = "Save popup text",
                            onClick = {
                                steps = steps.map {
                                    if (it.id == step.id) it.copy(dialogAnswer = "text:$popupTextIn") else it
                                }
                                stepToEdit = null
                            },
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    DdgSecondaryButton(
                        text = "Delete Step",
                        onClick = {
                            steps = steps
                                .filter { it.id != step.id }
                                .mapIndexed { i, s -> s.copy(sequenceIndex = i + 1) }
                            stepToEdit = null
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    DdgSecondaryButton(
                        text = "Cancel",
                        onClick = { stepToEdit = null },
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionCard(
    title: String,
    icon: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .background(AutomationTheme.colors.backgrounds.background, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(icon, fontSize = 20.sp)
        Spacer(Modifier.width(8.dp))
        Text(
            title,
            color = AutomationTheme.colors.text.primary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = VarelaRound,
        )
    }
}

private fun loopLabel(step: RecordedStep, steps: List<RecordedStep>): String {
    if (step.kind == StepKind.LoopStart) return "Start Loop x${step.loopTimes}"
    if (step.kind == StepKind.LoopEnd) return "End Loop"
    val a = steps.indexOfFirst { it.id == step.loopFromId } + 1
    val b = steps.indexOfFirst { it.id == step.loopToId } + 1
    val wait = if (step.waitMs > 0) ", ${step.waitMs / 1000}s between rounds" else ""
    return if (a > 0 && b >= a) "Loop steps $a-$b x ${step.loopTimes}$wait" else "Loop (its steps were deleted)"
}

private fun stepSubtitle(step: RecordedStep): String = when {
    step.dialogAnswer.startsWith("text:") -> "Types into popup: ${step.dialogAnswer.removePrefix("text:").ifEmpty { "(nothing)" }}"
    step.kind == StepKind.LoopStart -> "Loop - steps below repeat until End Loop"
    step.kind == StepKind.LoopEnd -> "Loop - repeats from the matching Start Loop"
    step.isLoop -> "Type: Loop (repeats a block of steps)"
    step.kind == StepKind.Field && step.fieldType == "choice" ->
        if (step.dataKey.isNotBlank()) "Choice - from My Data: ${step.dataKey}" else "Choice - picks: ${step.buttonLabel.replace("\u2016", ", ").ifBlank { "(not set)" }}"
    step.kind == StepKind.RefreshPage -> "Action: reload the page"
    else -> "Type: ${step.kind.name}"
}

@Composable
private fun LoopNumberField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 12.sp) },
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun LoopTextField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 12.sp) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
