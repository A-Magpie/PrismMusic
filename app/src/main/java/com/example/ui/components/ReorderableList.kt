package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.ui.theme.DarkCardGlass
import com.example.ui.theme.TextMuted
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Reusable drag-and-drop reorderable list with a left-side drag handle (matching QueueSheet).
 * Shown ONLY while the user is actively editing a list in Custom Order mode.
 */
@Composable
fun <T> ReorderableCustomOrderList(
    items: List<T>,
    keySelector: (T) -> String,
    accentColor: Color,
    onOrderChanged: (List<T>) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(bottom = 120.dp),
    itemContent: @Composable (item: T, isDragging: Boolean) -> Unit
) {
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val itemHeightPx = with(density) { 68.dp.toPx() }
    val scrollThresholdPx = with(density) { 70.dp.toPx() }

    val localItems = remember { mutableStateListOf<T>() }
    var isDraggingActive by remember { mutableStateOf(false) }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var currentTargetIndex by remember { mutableStateOf<Int?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(items, isDraggingActive) {
        if (!isDraggingActive) {
            localItems.clear()
            localItems.addAll(items)
        }
    }

    fun checkAndSwap(curIdx: Int) {
        val visibleItems = listState.layoutInfo.visibleItemsInfo
        val draggedItem = visibleItems.find { it.index == curIdx } ?: return
        val draggedCenter = draggedItem.offset + (draggedItem.size / 2) + dragOffsetY

        if (dragOffsetY > 0 && curIdx < localItems.size - 1) {
            val nextItem = visibleItems.find { it.index == curIdx + 1 }
            if (nextItem != null) {
                val nextCenter = nextItem.offset + (nextItem.size / 2)
                if (draggedCenter > nextCenter) {
                    val moved = localItems.removeAt(curIdx)
                    localItems.add(curIdx + 1, moved)
                    currentTargetIndex = curIdx + 1
                    dragOffsetY -= (nextItem.offset - draggedItem.offset)
                }
            } else if (dragOffsetY > itemHeightPx * 0.6f) {
                val moved = localItems.removeAt(curIdx)
                localItems.add(curIdx + 1, moved)
                currentTargetIndex = curIdx + 1
                dragOffsetY -= itemHeightPx
            }
        } else if (dragOffsetY < 0 && curIdx > 0) {
            val prevItem = visibleItems.find { it.index == curIdx - 1 }
            if (prevItem != null) {
                val prevCenter = prevItem.offset + (prevItem.size / 2)
                if (draggedCenter < prevCenter) {
                    val moved = localItems.removeAt(curIdx)
                    localItems.add(curIdx - 1, moved)
                    currentTargetIndex = curIdx - 1
                    dragOffsetY += (draggedItem.offset - prevItem.offset)
                }
            } else if (dragOffsetY < -itemHeightPx * 0.6f) {
                val moved = localItems.removeAt(curIdx)
                localItems.add(curIdx - 1, moved)
                currentTargetIndex = curIdx - 1
                dragOffsetY += itemHeightPx
            }
        }
    }

    val currentIsDragging by rememberUpdatedState(isDraggingActive)
    val currentTarget by rememberUpdatedState(currentTargetIndex)

    LaunchedEffect(isDraggingActive) {
        if (!isDraggingActive) return@LaunchedEffect
        while (isActive && currentIsDragging) {
            val cur = currentTarget ?: break
            val visible = listState.layoutInfo.visibleItemsInfo
            val draggedItem = visible.find { it.index == cur }
            val viewportStart = listState.layoutInfo.viewportStartOffset.toFloat()
            val viewportEnd = listState.layoutInfo.viewportEndOffset.toFloat()

            if (draggedItem != null && viewportEnd > 0) {
                val itemVisualTop = draggedItem.offset + dragOffsetY
                val itemVisualBottom = itemVisualTop + draggedItem.size

                if (itemVisualTop < viewportStart + scrollThresholdPx && listState.canScrollBackward) {
                    val factor = ((viewportStart + scrollThresholdPx - itemVisualTop) / scrollThresholdPx).coerceIn(0.2f, 1f)
                    val delta = -(14f * factor)
                    listState.scrollBy(delta)
                    dragOffsetY += delta
                    checkAndSwap(currentTargetIndex ?: cur)
                } else if (itemVisualBottom > viewportEnd - scrollThresholdPx && listState.canScrollForward) {
                    val factor = ((itemVisualBottom - (viewportEnd - scrollThresholdPx)) / scrollThresholdPx).coerceIn(0.2f, 1f)
                    val delta = 14f * factor
                    listState.scrollBy(delta)
                    dragOffsetY += delta
                    checkAndSwap(currentTargetIndex ?: cur)
                }
            }
            delay(16)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = contentPadding
    ) {
        itemsIndexed(
            items = localItems,
            key = { _, item -> keySelector(item) }
        ) { _, item ->
            val itemKey = keySelector(item)
            val isDragging = (draggingKey == itemKey)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .zIndex(if (isDragging) 10f else 0f)
                    .graphicsLayer {
                        if (isDragging) {
                            translationY = dragOffsetY
                            scaleX = 1.02f
                            scaleY = 1.02f
                        }
                    }
                    .then(
                        if (isDragging) {
                            Modifier.background(
                                accentColor.copy(alpha = 0.14f),
                                RoundedCornerShape(14.dp)
                            )
                        } else Modifier
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left-side drag handle (matches QueueSheet)
                Box(
                    modifier = Modifier
                        .size(width = 40.dp, height = 56.dp)
                        .pointerInput(itemKey) {
                            detectDragGestures(
                                onDragStart = {
                                    val liveIdx = localItems.indexOfFirst { keySelector(it) == itemKey }
                                    if (liveIdx != -1) {
                                        isDraggingActive = true
                                        draggingKey = itemKey
                                        currentTargetIndex = liveIdx
                                        dragOffsetY = 0f
                                    }
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    dragOffsetY += dragAmount.y
                                    val curIdx = currentTargetIndex
                                        ?: localItems.indexOfFirst { keySelector(it) == itemKey }
                                    if (curIdx in localItems.indices) {
                                        checkAndSwap(curIdx)
                                    }
                                },
                                onDragEnd = {
                                    onOrderChanged(localItems.toList())
                                    isDraggingActive = false
                                    draggingKey = null
                                    currentTargetIndex = null
                                    dragOffsetY = 0f
                                },
                                onDragCancel = {
                                    onOrderChanged(localItems.toList())
                                    isDraggingActive = false
                                    draggingKey = null
                                    currentTargetIndex = null
                                    dragOffsetY = 0f
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.DragHandle,
                        contentDescription = "Drag to reorder",
                        tint = if (isDragging) accentColor else TextMuted,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Box(modifier = Modifier.weight(1f)) {
                    itemContent(item, isDragging)
                }
            }
        }
    }
}
