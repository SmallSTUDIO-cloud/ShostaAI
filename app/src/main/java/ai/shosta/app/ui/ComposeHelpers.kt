package ai.shosta.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.StateFlow

/**
 * Minimal StateFlow -> Compose State bridge.
 *
 * Avoids pulling in lifecycle-runtime-compose just for collectAsStateWithLifecycle;
 * the ViewModel scope already ties collection to the UI lifecycle.
 */
@Composable
fun <T> StateFlow<T>.asComposeState(): State<T> {
    val flow = this
    val state = remember(flow) { mutableStateOf(flow.value) }
    LaunchedEffect(flow) {
        flow.collect { state.value = it }
    }
    return state
}

/** Property-delegate sugar for [asComposeState]. */
@Composable
operator fun <T> StateFlow<T>.getValueAsState(): T = asComposeState().value