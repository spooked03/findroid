package dev.jdtech.jellyfin.film.presentation.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.film.R as FilmR
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.HomeItem
import dev.jdtech.jellyfin.models.HomeSection
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.toView
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import timber.log.Timber

@HiltViewModel
class HomeViewModel
@Inject
constructor(
    val repository: JellyfinRepository,
    val appPreferences: AppPreferences,
    val database: ServerDatabaseDao,
) : ViewModel() {
    private val _state = MutableStateFlow(HomeState())
    val state = _state.asStateFlow()

    private val loadTrigger = Channel<Unit>(Channel.CONFLATED)

    private val uuidSuggestions = UUID.fromString("31e47044-9b79-4bb0-99d0-0e477ed65420")
    private val uuidContinueWatching =
        UUID(4937169328197226115, -4704919157662094443) // 44845958-8326-4e83-beb4-c4f42e9eeb95
    private val uuidNextUp =
        UUID(1783371395749072194, -6164625418200444295) // 18bfced5-f237-4d42-aa72-d9d7fed19279

    private val uiTextContinueWatching = UiText.StringResource(FilmR.string.continue_watching)
    private val uiTextNextUp = UiText.StringResource(FilmR.string.next_up)

    init {
        viewModelScope.launch(Dispatchers.Default) {
            loadTrigger.receiveAsFlow().collectLatest { performLoadData() }
        }
    }

    fun loadData() {
        Timber.i("Loading data")
        loadTrigger.trySend(Unit)
    }

    private suspend fun performLoadData() {
        _state.update { it.copy(isLoading = true, error = null) }
        try {
            coroutineScope {
                launch { loadSection { loadServerName() } }
                launch { loadSection { loadSuggestions() } }
                launch { loadSection { loadResumeItems() } }
                launch { loadSection { loadNextUpItems() } }
                launch { loadSection { loadViews() } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            _state.update { it.copy(error = e) }
        }
        currentCoroutineContext().ensureActive()
        _state.update { it.copy(isLoading = false) }
    }

    private suspend fun <T> loadSection(load: suspend () -> T): T? =
        try {
            load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            _state.update { it.copy(error = it.error ?: e) }
            null
        }

    private suspend fun loadServerName() {
        val serverId = appPreferences.getValue(appPreferences.currentServer) ?: return
        val server = database.getServer(serverId)
        if (server != null) {
            _state.update { it.copy(server = server) }
        }
    }

    private suspend fun loadSuggestions() {
        Timber.i("Loading suggestions")
        if (!appPreferences.getValue(appPreferences.homeSuggestions)) {
            _state.update { it.copy(suggestionsSection = null) }
            return
        }

        val items = repository.getSuggestions()

        val section =
            if (items.isEmpty()) {
                null
            } else {
                HomeItem.Suggestions(id = uuidSuggestions, items = items)
            }

        _state.update { it.copy(suggestionsSection = section) }
    }

    private suspend fun loadResumeItems() {
        Timber.i("Loading resume items")
        if (!appPreferences.getValue(appPreferences.homeContinueWatching)) {
            _state.update { it.copy(resumeSection = null) }
            return
        }

        val resumeItems = repository.getResumeItems()

        val section =
            if (resumeItems.isEmpty()) {
                null
            } else {
                HomeItem.Section(
                    HomeSection(uuidContinueWatching, uiTextContinueWatching, resumeItems),
                )
            }

        _state.update { it.copy(resumeSection = section) }
    }

    private suspend fun loadNextUpItems() {
        Timber.i("Loading next up items")
        if (!appPreferences.getValue(appPreferences.homeNextUp)) {
            _state.update { it.copy(nextUpSection = null) }
            return
        }

        val nextUpItems = repository.getNextUp()

        val section =
            if (nextUpItems.isEmpty()) {
                null
            } else {
                HomeItem.Section(HomeSection(uuidNextUp, uiTextNextUp, nextUpItems))
            }

        _state.update { it.copy(nextUpSection = section) }
    }

    private suspend fun loadViews() {
        Timber.i("Loading views")
        if (!appPreferences.getValue(appPreferences.homeLatest)) {
            _state.update { it.copy(views = emptyList()) }
            return
        }

        val views =
            repository.getUserViews().filter { view ->
                CollectionType.fromString(view.collectionType?.serialName) in
                    CollectionType.supported
            }
        if (views.isEmpty()) {
            _state.update { it.copy(views = emptyList()) }
            return
        }

        val semaphore = Semaphore(MAX_CONCURRENT_VIEW_REQUESTS)
        val results = coroutineScope {
            views
                .map { view ->
                    async {
                        semaphore.withPermit {
                            loadSection { view to repository.getLatestMedia(view.id) }
                        }
                    }
                }
                .awaitAll()
        }

        if (results.all { it == null }) return

        val items = results.mapNotNull { result ->
            val (view, latest) = result ?: return@mapNotNull null
            if (latest.isEmpty()) return@mapNotNull null
            HomeItem.ViewItem(view.toView(latest))
        }

        _state.update { it.copy(views = items) }
    }

    fun onAction(action: HomeAction) {
        when (action) {
            is HomeAction.OnRetryClick -> {
                loadData()
            }
            else -> Unit
        }
    }

    private companion object {
        const val MAX_CONCURRENT_VIEW_REQUESTS = 6
    }
}
