package app.ultima.domain

data class Workspace(val name: String)
sealed interface WorkspaceFailure { data object LocalStorageUnavailable : WorkspaceFailure }
interface WorkspaceRepository { suspend fun load(): Workspace }
class OpenWorkspace(private val repository: WorkspaceRepository) {
    suspend operator fun invoke(): Workspace = repository.load()
}
