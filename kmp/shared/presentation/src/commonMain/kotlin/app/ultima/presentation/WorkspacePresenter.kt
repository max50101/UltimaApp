package app.ultima.presentation

import app.ultima.domain.OpenWorkspace
import app.ultima.domain.Workspace
import app.ultima.domain.WorkspaceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface WorkspaceState {
    data object Loading : WorkspaceState

    data class Ready(val workspace: Workspace) : WorkspaceState

    data class Failed(val failure: WorkspaceFailure) : WorkspaceState
}

class WorkspacePresenter(private val open: OpenWorkspace) {
    private val mutableState = MutableStateFlow<WorkspaceState>(WorkspaceState.Loading)
    val state = mutableState.asStateFlow()

    suspend fun start() {
        mutableState.value = WorkspaceState.Loading
        try {
            mutableState.value = WorkspaceState.Ready(open())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = WorkspaceState.Failed(WorkspaceFailure.LocalStorageUnavailable)
        }
    }
}
