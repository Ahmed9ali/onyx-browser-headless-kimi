package com.onyx.browser.ui.tabs

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Brave-style drag handling for the tab grids.
 *
 *  - Long-press a card and drag: the card follows the finger and the other cards make room (reorder).
 *  - Drop a dragged tab onto another tab or a tab group card: merge
 *    (tab on tab = new group, tab on group = add to group).
 *  - Long-press and release without moving: reports [onLongPress] so the usual options menu still works.
 *
 * Grid items must use stable keys. The helper only deals in keys; the caller maps them back to tabs/groups.
 */
internal const val GROUP_KEY_PREFIX = "group_card_"

internal fun groupGridKey(groupId: String): String = GROUP_KEY_PREFIX + groupId

internal fun isGroupGridKey(key: Any?): Boolean = (key as? String)?.startsWith(GROUP_KEY_PREFIX) == true

internal fun groupIdFromGridKey(key: Any): String = (key as String).removePrefix(GROUP_KEY_PREFIX)

@Stable
internal class TabGridDragState(
    private val gridState: LazyGridState,
    private val scope: CoroutineScope,
    private val edgeScrollZonePx: Float,
    private val maxScrollStepPx: Float,
    private val movedThresholdPx: Float,
    private val outsideSlackPx: Float,
    private val allowDropOutside: Boolean,
    private val canMerge: (dragged: Any, target: Any) -> Boolean,
    private val performHaptic: () -> Unit,
    private val contentPaddingStartPx: Float = 0f,
    private val mergeStickyMarginPx: Float = 0f,
    private val performMergeHaptic: () -> Unit = performHaptic
) {
    /** Local, live order of grid keys while dragging (and briefly after the drop). */
    val order = mutableStateListOf<Any>()

    /** Latest order coming from the data layer. Assigned by the caller on every composition. */
    var sourceKeys: List<Any> = emptyList()

    var draggingKey by mutableStateOf<Any?>(null)
        private set
    var mergeTargetKey by mutableStateOf<Any?>(null)
        private set
    var isOutside by mutableStateOf(false)
        private set
    var holdLocalOrder by mutableStateOf(false)
        private set
    var lastPressPosition by mutableStateOf(Offset.Zero)
        private set
    var lastAreaSize by mutableStateOf(IntSize.Zero)
        private set

    private var pointer by mutableStateOf(Offset.Zero)
    private var grabOffset = Offset.Zero
    private var draggedItemSize = IntSize.Zero
    private var startPointer = Offset.Zero
    private var areaSize = IntSize.Zero
    private var reordered = false
    private var autoScrollJob: Job? = null
    private var swapJob: Job? = null
    private var pendingSwapKey: Any? = null
    private var lastEdgeTargetKey: Any? = null
    private var lastEdgeDistToCenter: Float = Float.MAX_VALUE

    var onLongPress: (Any) -> Unit = {}
    var onMerge: (dragged: Any, target: Any) -> Unit = { _, _ -> }
    var onCommitOrder: (List<Any>) -> Unit = {}
    var onDropOutside: (Any) -> Unit = {}

    /** True while the grid should render [order] instead of the data layer's order. */
    val useLocalOrder: Boolean
        get() = draggingKey != null || holdLocalOrder

    fun releaseLocalOrder() {
        if (draggingKey == null) holdLocalOrder = false
    }

    // ── coordinate conversion & hit testing ─────────────────────────────────

    /**
     * Converts a pointer position in the LazyVerticalGrid's outer layout coordinates into the
     * item coordinate space used by [LazyGridItemInfo.offset].
     */
    private fun toContentSpace(layoutPoint: Offset): Offset {
        val layoutInfo = gridState.layoutInfo
        val topPad = layoutInfo.beforeContentPadding.toFloat()
        val minItemX = layoutInfo.visibleItemsInfo.minOfOrNull { it.offset.x } ?: 0
        val startPad = if (minItemX == 0) contentPaddingStartPx else 0f
        return Offset(layoutPoint.x - startPad, layoutPoint.y - topPad)
    }

    /**
     * Visual center (in content space) of the shrunken floating card currently being dragged.
     * Accounts for the grab pivot so grabbing near a card's edge still matches what the user sees.
     */
    private fun draggedVisualCenter(contentPointer: Offset): Offset {
        val w = draggedItemSize.width.toFloat()
        val h = draggedItemSize.height.toFloat()
        if (w <= 0f || h <= 0f) return contentPointer
        return contentPointer + (Offset(w / 2f, h / 2f) - grabOffset) * DRAG_CARD_SCALE
    }

    private fun itemAt(contentPoint: Offset, exclude: Any? = null): LazyGridItemInfo? =
        gridState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            info.key != exclude &&
                contentPoint.x >= info.offset.x && contentPoint.x <= info.offset.x + info.size.width &&
                contentPoint.y >= info.offset.y && contentPoint.y <= info.offset.y + info.size.height
        }

    private fun infoFor(key: Any): LazyGridItemInfo? =
        gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    private fun isInsideMergeZone(
        contentPoint: Offset,
        target: LazyGridItemInfo,
        sticky: Boolean
    ): Boolean {
        val cx = target.offset.x + target.size.width / 2f
        val cy = target.offset.y + target.size.height / 2f
        val isGroup = isGroupGridKey(target.key)
        val halfW: Float
        val halfH: Float
        if (sticky) {
            halfW = target.size.width * 0.50f + mergeStickyMarginPx
            halfH = target.size.height * 0.50f + mergeStickyMarginPx
        } else {
            val fraction = if (isGroup) GROUP_MERGE_ZONE_FRACTION else TAB_MERGE_ZONE_FRACTION
            halfW = target.size.width * fraction
            halfH = target.size.height * fraction
        }
        return abs(contentPoint.x - cx) <= halfW && abs(contentPoint.y - cy) <= halfH
    }

    /** How far the dragged card has to be translated from its current grid slot to sit under the finger. */
    fun translationFor(key: Any, currentScale: Float = 1f, topClearancePx: Float = 0f): Offset {
        if (key != draggingKey) return Offset.Zero
        val info = infoFor(key) ?: return Offset.Zero
        val contentPos = toContentSpace(pointer)
        val raw = contentPos - grabOffset - Offset(info.offset.x.toFloat(), info.offset.y.toFloat())
        if (allowDropOutside) return raw

        val topPad = gridState.layoutInfo.beforeContentPadding.toFloat()
        val itemTopInViewport = info.offset.y.toFloat() + topPad
        val minTranslationY = topClearancePx - itemTopInViewport - grabOffset.y * (1f - currentScale)
        return Offset(raw.x, raw.y.coerceAtLeast(minTranslationY))
    }

    /** Pivot (as a fraction of the card) under the finger, so the shrunken card stays attached to it. */
    fun pivotFor(key: Any): TransformOrigin {
        if (key != draggingKey) return TransformOrigin.Center
        val info = infoFor(key) ?: return TransformOrigin.Center
        val w = info.size.width.toFloat().coerceAtLeast(1f)
        val h = info.size.height.toFloat().coerceAtLeast(1f)
        return TransformOrigin(
            (grabOffset.x / w).coerceIn(0f, 1f),
            (grabOffset.y / h).coerceIn(0f, 1f)
        )
    }

    // ── gesture callbacks ───────────────────────────────────────────────────

    fun onDragStart(position: Offset, size: IntSize): Boolean {
        val contentPos = toContentSpace(position)
        val hit = itemAt(contentPos) ?: return false
        areaSize = size
        lastAreaSize = size
        lastPressPosition = position
        order.clear()
        order.addAll(sourceKeys)
        if (hit.key !in order) return false
        grabOffset = contentPos - Offset(hit.offset.x.toFloat(), hit.offset.y.toFloat())
        draggedItemSize = hit.size
        pointer = position
        startPointer = position
        reordered = false
        mergeTargetKey = null
        isOutside = false
        lastEdgeTargetKey = null
        lastEdgeDistToCenter = Float.MAX_VALUE
        holdLocalOrder = true
        draggingKey = hit.key
        performHaptic()
        startAutoScroll()
        return true
    }

    fun onDragTo(position: Offset, size: IntSize) {
        if (draggingKey == null) return
        areaSize = size
        pointer = position
        updateHover()
    }

    fun onDragEnd() {
        val key = draggingKey ?: return
        autoScrollJob?.cancel()
        cancelPendingSwap()
        val merge = mergeTargetKey
        val outside = isOutside
        val movedFar = (pointer - startPointer).getDistance() > movedThresholdPx
        val didReorder = reordered
        val finalOrder = order.toList()

        draggingKey = null
        mergeTargetKey = null
        isOutside = false
        reordered = false
        lastEdgeTargetKey = null
        lastEdgeDistToCenter = Float.MAX_VALUE

        when {
            merge != null -> {
                holdLocalOrder = false
                onMerge(key, merge)
            }
            outside && allowDropOutside -> {
                holdLocalOrder = false
                onDropOutside(key)
            }
            didReorder -> {
                // keep rendering the local order until the data layer has caught up
                holdLocalOrder = true
                onCommitOrder(finalOrder)
            }
            !movedFar -> {
                holdLocalOrder = false
                onLongPress(key)
            }
            else -> holdLocalOrder = false
        }
    }

    fun onDragCancel() {
        autoScrollJob?.cancel()
        cancelPendingSwap()
        draggingKey = null
        mergeTargetKey = null
        isOutside = false
        reordered = false
        lastEdgeTargetKey = null
        lastEdgeDistToCenter = Float.MAX_VALUE
        holdLocalOrder = false
    }

    // ── hover / reorder / merge logic ───────────────────────────────────────

    private fun setMergeTarget(newTarget: Any?) {
        if (mergeTargetKey != newTarget) {
            mergeTargetKey = newTarget
            if (newTarget != null) {
                performMergeHaptic()
            }
        }
        if (newTarget != null) {
            cancelPendingSwap()
            lastEdgeTargetKey = null
            lastEdgeDistToCenter = Float.MAX_VALUE
        }
    }

    private fun updateHover() {
        val dragKey = draggingKey ?: return

        isOutside = allowDropOutside && (
            pointer.x < -outsideSlackPx || pointer.y < -outsideSlackPx ||
                pointer.x > areaSize.width + outsideSlackPx || pointer.y > areaSize.height + outsideSlackPx
            )

        val contentPointer = toContentSpace(pointer)
        val visualCenter = draggedVisualCenter(contentPointer)
        val pointerTarget = itemAt(contentPointer, exclude = dragKey)
        val centerTarget = itemAt(visualCenter, exclude = dragKey)

        // 1. If the pointer directly enters a *different* mergeable card's merge zone, switch to it immediately.
        if (pointerTarget != null &&
            pointerTarget.key != mergeTargetKey &&
            canMerge(dragKey, pointerTarget.key) &&
            (isInsideMergeZone(contentPointer, pointerTarget, sticky = false) ||
                isInsideMergeZone(visualCenter, pointerTarget, sticky = false))
        ) {
            setMergeTarget(pointerTarget.key)
            return
        }

        // 2. Sticky lock: once locked onto a merge target, keep it locked across its full card bounds
        //    plus a small grace margin so finger lift-off jitter never cancels a drop into a group.
        val currentMerge = mergeTargetKey
        if (currentMerge != null) {
            val currentInfo = infoFor(currentMerge)
            if (currentInfo != null &&
                canMerge(dragKey, currentMerge) &&
                (isInsideMergeZone(contentPointer, currentInfo, sticky = true) ||
                    isInsideMergeZone(visualCenter, currentInfo, sticky = true))
            ) {
                cancelPendingSwap()
                return
            }
        }

        // 3. Check entry into a mergeable target via either finger pointer or floating card visual center.
        if (pointerTarget != null &&
            canMerge(dragKey, pointerTarget.key) &&
            (isInsideMergeZone(contentPointer, pointerTarget, sticky = false) ||
                isInsideMergeZone(visualCenter, pointerTarget, sticky = false))
        ) {
            setMergeTarget(pointerTarget.key)
            return
        }
        if (centerTarget != null &&
            canMerge(dragKey, centerTarget.key) &&
            isInsideMergeZone(visualCenter, centerTarget, sticky = false)
        ) {
            setMergeTarget(centerTarget.key)
            return
        }

        setMergeTarget(null)

        if (pointerTarget == null) {
            cancelPendingSwap()
            lastEdgeTargetKey = null
            lastEdgeDistToCenter = Float.MAX_VALUE
            return
        }

        // 4. Edge-dwell reordering.
        //    For mergeable targets, postpone swaps while the user is actively moving inward toward the
        //    card's center, and require a slightly longer dwell on the thin outer rim so the target card
        //    never dodges away right as the user tries to drop inside it.
        val targetKey = pointerTarget.key
        val targetMergeable = canMerge(dragKey, targetKey)
        if (targetMergeable) {
            val cx = pointerTarget.offset.x + pointerTarget.size.width / 2f
            val cy = pointerTarget.offset.y + pointerTarget.size.height / 2f
            val dist = hypot(contentPointer.x - cx, contentPointer.y - cy)
            val movingInward = lastEdgeTargetKey == targetKey && dist < lastEdgeDistToCenter - 1.5f
            lastEdgeTargetKey = targetKey
            lastEdgeDistToCenter = dist
            if (movingInward) {
                cancelPendingSwap()
                return
            }
        } else {
            lastEdgeTargetKey = null
            lastEdgeDistToCenter = Float.MAX_VALUE
        }

        if (pendingSwapKey != targetKey) {
            cancelPendingSwap()
            pendingSwapKey = targetKey
            val dwellMs = if (targetMergeable) MERGEABLE_SWAP_DWELL_MS else SWAP_DWELL_MS
            swapJob = scope.launch {
                delay(dwellMs)
                performSwap(targetKey)
            }
        }
    }

    private fun cancelPendingSwap() {
        swapJob?.cancel()
        swapJob = null
        pendingSwapKey = null
    }

    private fun performSwap(targetKey: Any) {
        val dragKey = draggingKey ?: return
        pendingSwapKey = null
        val stillThere = itemAt(toContentSpace(pointer), exclude = dragKey)?.key == targetKey
        if (!stillThere || mergeTargetKey != null) return
        val from = order.indexOf(dragKey)
        val to = order.indexOf(targetKey)
        if (from != -1 && to != -1 && from != to) {
            order.add(to, order.removeAt(from))
            reordered = true
        }
    }

    internal companion object {
        const val DRAG_CARD_SCALE = 0.88f
        const val DRAG_CARD_MERGE_SCALE = 0.80f
        const val GROUP_MERGE_ZONE_FRACTION = 0.46f
        const val TAB_MERGE_ZONE_FRACTION = 0.43f
        const val SWAP_DWELL_MS = 160L
        const val MERGEABLE_SWAP_DWELL_MS = 340L
    }

    // ── edge auto-scroll ────────────────────────────────────────────────────

    private fun startAutoScroll() {
        autoScrollJob?.cancel()
        autoScrollJob = scope.launch {
            while (isActive && draggingKey != null) {
                val height = gridState.layoutInfo.viewportSize.height.toFloat()
                val y = pointer.y
                val step = when {
                    y < edgeScrollZonePx -> -((edgeScrollZonePx - y).coerceIn(0f, edgeScrollZonePx) / edgeScrollZonePx) * maxScrollStepPx
                    y > height - edgeScrollZonePx -> ((y - (height - edgeScrollZonePx)).coerceIn(0f, edgeScrollZonePx) / edgeScrollZonePx) * maxScrollStepPx
                    else -> 0f
                }
                if (step != 0f) {
                    gridState.scrollBy(step)
                    updateHover()
                }
                withFrameNanos { }
            }
        }
    }
}

/**
 * Attach to the LazyVerticalGrid itself. Works in the Initial pass so that, once the long-press fires,
 * the cards' own swipe-to-close / click handlers and the grid's scrolling no longer see the gesture.
 */
internal fun Modifier.tabGridDrag(state: TabGridDragState): Modifier = pointerInput(state) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (!awaitLongPressInitial(down)) return@awaitEachGesture
        if (!state.onDragStart(down.position, size)) return@awaitEachGesture

        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null) {
                state.onDragCancel()
                break
            }
            if (!change.pressed) {
                // swallow the release so the card underneath doesn't also receive a click
                change.consume()
                state.onDragEnd()
                break
            }
            change.consume()
            if (change.position != change.previousPosition) {
                state.onDragTo(change.position, size)
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitLongPressInitial(down: PointerInputChange): Boolean {
    val slop = viewConfiguration.touchSlop
    var cancelled = false
    val timedOut = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null ||
                !change.pressed ||
                change.isConsumed ||
                (change.position - down.position).getDistance() > slop
            ) {
                cancelled = true
                return@withTimeoutOrNull
            }
        }
    }
    return !cancelled && timedOut == null
}

/**
 * Visual treatment (Brave-like): the card being dragged shrinks to a small card that stays under the finger;
 * the card it hovers over grows slightly and gets a highlighted ring + subtle tint to show it will merge.
 */
internal fun Modifier.tabDragVisual(
    key: Any,
    state: TabGridDragState,
    ringColor: Color,
    cornerRadiusPx: Float
): Modifier = composed {
    val isDragged = state.draggingKey == key
    val isMergeTarget = state.mergeTargetKey == key
    val hasMergeTarget = state.mergeTargetKey != null
    val dragScale by animateFloatAsState(
        targetValue = when {
            isDragged && hasMergeTarget -> TabGridDragState.DRAG_CARD_MERGE_SCALE
            isDragged -> TabGridDragState.DRAG_CARD_SCALE
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "dragScale"
    )
    val targetScale by animateFloatAsState(
        targetValue = if (isMergeTarget) 1.035f else 1f,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMedium),
        label = "mergeTargetScale"
    )
    val ringAlpha by animateFloatAsState(
        targetValue = if (isMergeTarget) 1f else 0f,
        label = "mergeRingAlpha"
    )

    this
        .zIndex(if (isDragged) 2f else if (isMergeTarget) 1f else 0f)
        .graphicsLayer {
            transformOrigin = state.pivotFor(key)
            if (state.draggingKey == key) {
                val t = state.translationFor(
                    key = key,
                    currentScale = dragScale,
                    topClearancePx = 4.dp.toPx()
                )
                translationX = t.x
                translationY = t.y
                scaleX = dragScale
                scaleY = dragScale
                alpha = if (state.isOutside) 0.65f else 0.96f
                shadowElevation = 20f
            } else {
                scaleX = maxOf(dragScale, targetScale)
                scaleY = maxOf(dragScale, targetScale)
            }
        }
        .drawWithContent {
            drawContent()
            if (ringAlpha > 0.01f) {
                val strokePx = 3.dp.toPx()
                val halfStroke = strokePx / 2f
                val insetRadius = (cornerRadiusPx - halfStroke).coerceAtLeast(0f)
                drawRoundRect(
                    color = ringColor.copy(alpha = 0.14f * ringAlpha),
                    cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
                )
                drawRoundRect(
                    color = ringColor.copy(alpha = ringAlpha),
                    topLeft = Offset(halfStroke, halfStroke),
                    size = Size(
                        (size.width - strokePx).coerceAtLeast(0f),
                        (size.height - strokePx).coerceAtLeast(0f)
                    ),
                    cornerRadius = CornerRadius(insetRadius, insetRadius),
                    style = Stroke(width = strokePx)
                )
            }
        }
}
