package com.example.ui.components

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Minimum gap between automatic ON_RESUME refreshes so switching apps cannot drain battery. */
const val DEFAULT_AUTO_REFRESH_COOLDOWN_MS = 15_000L

/**
 * Cohesive Material 3 pull-down refresh container used across Ayo Converter lists.
 * Always pairs manual swipe-to-refresh with zero background polling.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AyoPullToRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    contentAlignment: Alignment = Alignment.TopCenter,
    content: @Composable BoxScope.() -> Unit
) {
    val state = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        state = state,
        modifier = modifier,
        contentAlignment = contentAlignment,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = state,
                isRefreshing = isRefreshing,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        },
        content = content
    )
}

/**
 * Battery-safe automatic refresh when the user returns to the screen (`ON_RESUME`).
 * Never runs timers or background polling, and enforces [minIntervalMs] between runs
 * so rapid app switching cannot spam I/O or crash.
 */
@Composable
fun AutoRefreshOnResume(
    minIntervalMs: Long = DEFAULT_AUTO_REFRESH_COOLDOWN_MS,
    skipInitial: Boolean = true,
    onRefresh: () -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnRefresh by rememberUpdatedState(onRefresh)
    var lastRunMs by remember { mutableLongStateOf(0L) }
    var skippedFirst by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner, minIntervalMs, skipInitial) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (skipInitial && !skippedFirst) {
                    skippedFirst = true
                    lastRunMs = System.currentTimeMillis()
                    return@LifecycleEventObserver
                }
                val now = System.currentTimeMillis()
                if (now - lastRunMs >= minIntervalMs) {
                    lastRunMs = now
                    currentOnRefresh()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}
