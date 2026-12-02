package io.pickwick.plus.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.pickwick.plus.data.AiModel
import io.pickwick.plus.data.AiSettings
import io.pickwick.plus.data.ModelCatalog
import io.pickwick.plus.data.ModelCatalogStore
import io.pickwick.plus.data.PrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class SettingsState(
    val apiKey: String = "",
    val model: String = AiSettings.DEFAULT_MODEL,
    /** The picker's list: cached first, replaced by a fresh fetch. */
    val models: List<AiModel> = emptyList(),
    val modelsLoading: Boolean = false,
    val modelsError: String? = null
)

/**
 * App-wide settings. One section today (AI for Music Discover); new sections
 * add their own fields here and their own block on [SettingsScreen].
 * Writes go straight to their stores — there is no Save button, so nothing
 * typed is ever lost to a back press.
 */
class SettingsViewModel(app: Application) : AndroidViewModel(app) {

    private val ai = AiSettings(PrefsStore(app, AiSettings.PREFS_NAME, scoped = false))
    private val catalogStore = ModelCatalogStore(app)

    private val _state = MutableStateFlow(
        SettingsState(apiKey = ai.apiKey, model = ai.model, models = catalogStore.load())
    )
    val state: StateFlow<SettingsState> = _state.asStateFlow()

    private var refreshJob: Job? = null

    init {
        if (catalogStore.isStale || _state.value.models.isEmpty()) refreshModels()
    }

    fun setApiKey(key: String) {
        ai.apiKey = key
        // The field shows what was typed; the store keeps it trimmed.
        _state.update { it.copy(apiKey = key) }
    }

    fun setModel(id: String) {
        ai.model = id
        _state.update { it.copy(model = ai.model) }
    }

    /**
     * Reload the catalog. A failure keeps whatever list is on screen (the
     * cache) and says so; it never empties the picker.
     */
    fun refreshModels() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            _state.update { it.copy(modelsLoading = true, modelsError = null) }
            try {
                val models = ModelCatalog.fetch()
                withContext(Dispatchers.IO) { catalogStore.save(models) }
                _state.update { it.copy(models = models, modelsLoading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("PickwickPlus: model catalog fetch failed (${e.javaClass.simpleName}: ${e.message})")
                _state.update {
                    it.copy(
                        modelsLoading = false,
                        modelsError = if (it.models.isEmpty()) "Couldn't load the model list"
                        else "Couldn't refresh — showing the saved list"
                    )
                }
            }
        }
    }
}
