package app.ultima.android

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.ultima.data.SqlTaskRepository
import app.ultima.data.openAndroidDatabase
import app.ultima.domain.TaskBoard
import app.ultima.presentation.BoardIntent
import app.ultima.presentation.TaskBoardPresenter
import app.ultima.presentation.TaskBoardState
import app.ultima.ui.TaskBoardScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WorkspaceViewModel(application: Application) : AndroidViewModel(application) {
    private var driver: app.cash.sqldelight.driver.android.AndroidSqliteDriver? = null
    private var presenter: TaskBoardPresenter? = null
    private val mutableState = MutableStateFlow(TaskBoardState())
    val state = mutableState.asStateFlow()

    init { viewModelScope.launch { open() } }

    private suspend fun open() {
        try {
            val database = withContext(Dispatchers.IO) {
                driver ?: openAndroidDatabase(getApplication()).also { driver = it }
            }
            val board = TaskBoardPresenter(TaskBoard(SqlTaskRepository(database, Dispatchers.IO)))
            presenter = board
            viewModelScope.launch { board.state.collect { mutableState.value = it } }
            board.start()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            mutableState.value = TaskBoardState(loading = false, error = "Could not open local storage. Your data is preserved. Retry to reload.")
        }
    }

    fun send(intent: BoardIntent) {
        viewModelScope.launch {
            val board = presenter
            if (board == null && intent == BoardIntent.Reload) open()
            else board?.handle(intent)
        }
    }

    override fun onCleared() { driver?.close() }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val model: WorkspaceViewModel = viewModel()
            val state by model.state.collectAsStateWithLifecycle()
            TaskBoardScreen(state, model::send)
        }
    }
}
