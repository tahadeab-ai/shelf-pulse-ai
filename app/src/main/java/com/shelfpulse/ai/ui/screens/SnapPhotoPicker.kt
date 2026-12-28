package com.shelfpulse.ai.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel

/** Activity-owned Main-thread receiver. Screen retirement cannot unregister
 * the physical launcher, and an old disposal cannot remove its successor. */
internal class PickerResultReceiver<T> {
    private var receiver: ((T, Long?) -> Unit)? = null

    fun bind(next: (T, Long?) -> Unit): () -> Unit {
        receiver = next
        return { if (receiver === next) receiver = null }
    }

    fun deliver(value: T, epoch: Long?): Boolean {
        val current = receiver ?: return false
        current(value, epoch)
        return true
    }
}

/** Consumption never depends on receiver lifetime or the selected screen. */
internal fun <T> finishPickerResult(
    id: String?,
    discard: Boolean,
    eligible: Boolean,
    value: T?,
    clear: () -> Unit,
    consume: (String) -> Long?,
    deliver: (T, Long?) -> Boolean,
    onUndelivered: () -> Unit = {}
) {
    if (id == null) return
    clear()
    val epoch = consume(id)
    if (value != null && !discard && eligible && !deliver(value, epoch) && epoch != null) {
        onUndelivered()
    }
}

class SnapPhotoPicker internal constructor(
    private val viewModel: SnapVerifyViewModel,
    private val launchId: MutableState<String?>,
    private val discardResult: MutableState<Boolean>,
    private val eligible: () -> Boolean
) {
    private val receivers = PickerResultReceiver<Uri>()
    private var launchSystem: (() -> Unit)? = null
    internal var retryNoticeGeneration by mutableStateOf<Long?>(null)
        private set

    internal fun clearRetryNotice() { retryNoticeGeneration = null }

    internal val hasLaunch: Boolean get() = launchId.value != null
    internal fun busy(): Boolean = hasLaunch || viewModel.pendingPickerId() != null
    internal fun isDeliveryEligible(): Boolean = eligible()

    internal fun bind(receiver: (Uri, Long?) -> Unit): () -> Unit = receivers.bind(receiver)

    internal fun setLauncher(launch: () -> Unit) { launchSystem = launch }

    /** Navigation/readiness loss drops the payload, not the physical ticket.
     * It remains busy until that launch's actual callback has arrived. */
    internal fun invalidateDelivery() {
        if (hasLaunch) discardResult.value = true
        clearRetryNotice()
    }

    internal fun result(uri: Uri?) {
        finishPickerResult(
            id = launchId.value,
            discard = discardResult.value,
            eligible = eligible(),
            value = uri,
            clear = {
                launchId.value = null
                discardResult.value = false
            },
            consume = viewModel::consumePicker,
            deliver = receivers::deliver,
            // ActivityResult may deliver before the recreated Snap destination
            // binds. Never retain/replay the URI; display a fresh selection notice.
            onUndelivered = { retryNoticeGeneration = viewModel.uiState.value.generation }
        )
    }

    internal fun launch(beforeLaunch: () -> Unit, onLaunchFailure: () -> Unit) {
        val launch = launchSystem ?: return
        if (!eligible() || busy() || !viewModel.beginPicker()) return
        val id = checkNotNull(viewModel.pendingPickerId())
        launchId.value = id
        discardResult.value = false
        clearRetryNotice()
        beforeLaunch()
        try {
            launch()
        } catch (_: RuntimeException) {
            viewModel.cancelPicker(id)
            if (launchId.value == id) {
                launchId.value = null
                discardResult.value = false
            }
            onLaunchFailure()
        }
    }
}

/** Must be called once in the stable Activity composition, not in a tab or
 * conditional scan destination. Save only launch identity and discard bit. */
@Composable
internal fun rememberSnapPhotoPicker(
    viewModel: SnapVerifyViewModel,
    eligible: () -> Boolean
): SnapPhotoPicker {
    val id = rememberSaveable { mutableStateOf<String?>(null) }
    val discard = rememberSaveable { mutableStateOf(false) }
    val currentEligibility by rememberUpdatedState(eligible)
    val picker = remember(viewModel) { SnapPhotoPicker(viewModel, id, discard) { currentEligibility() } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { picker.result(it) }
    SideEffect {
        picker.setLauncher {
            launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }
    return picker
}
