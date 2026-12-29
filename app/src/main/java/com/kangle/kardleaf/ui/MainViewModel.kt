package com.kangle.kardleaf.ui

import com.kangle.kardleaf.data.repository.FolderLock
import com.kangle.kardleaf.data.utils.EditorOpenSession
import com.kangle.kardleaf.data.utils.KardLeafLog
import com.kangle.kardleaf.data.utils.EditorBackTrace
import com.kangle.kardleaf.data.utils.KardLeafLogTags
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kangle.kardleaf.data.model.HistoryCleanupPreview
import com.kangle.kardleaf.data.model.Note
import com.kangle.kardleaf.data.model.NoteHistory
import com.kangle.kardleaf.data.model.NoteRecordSummary
import com.kangle.kardleaf.data.model.NoteRemark
import com.kangle.kardleaf.data.model.NoteSearchMatch
import com.kangle.kardleaf.data.model.NoteSearchOptions
import com.kangle.kardleaf.data.database.NoteLinkEntity
import com.kangle.kardleaf.data.repository.MetadataManager
import com.kangle.kardleaf.data.repository.MergeNotesOptions
import com.kangle.kardleaf.data.repository.MergeNotesResult
import com.kangle.kardleaf.data.repository.PrefsManager
import com.kangle.kardleaf.data.repository.RefreshResult
import com.kangle.kardleaf.data.repository.RoomNoteRepository
import com.kangle.kardleaf.data.repository.isJenc
import com.kangle.kardleaf.data.repository.MarkorBatch
import com.kangle.kardleaf.data.repository.MarkorPasswordRequired
import com.kangle.kardleaf.data.repository.noteBaseName
import com.kangle.kardleaf.data.repository.noteSuffix
import com.kangle.kardleaf.data.utils.NoteFormatUtils
import com.kangle.kardleaf.data.utils.NoteTextStats
import com.kangle.kardleaf.data.utils.SearchQueryUtils
import com.kangle.kardleaf.ui.viewmodel.EditorViewModel
import com.kangle.kardleaf.ui.viewmodel.DashboardViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val DASHBOARD_NOTE_PREVIEW_LIMIT = 200
private const val EDITOR_TRACE_TAG = "KardLeafEditorTrace"
private const val LARGE_NOTE_OPEN_TRACE_TAG = "KardLeafLargeNoteOpen"
private const val OPEN_PATH_PROBE_TAG = "KardLeafOpenPathProbe"
private val STARTUP_PERF_TRACE_TAG = KardLeafLogTags.STARTUP_PERF
private const val YAML_TAG_TRACE_TAG = "KardLeafYamlTags"
private const val CUSTOM_SORT_TRACE_TAG = "KardLeafCustomSort"
private const val SAVE_PATH_TRACE_TAG = "KardLeafSavePath"
private const val SEARCH_TRACE_TAG = "KardLeafSearchTrace"
private const val CUSTOM_SORT_FLASH_TAG = "KardLeafCustomSortFlash"
private const val FILE_TREE_TRACE_TAG = "KardLeafFileTree"
private val FOLDER_NAVIGATION_TRACE_TAG = KardLeafLogTags.FOLDER_NAVIGATION
private const val ALL_NOTES_CUSTOM_SORT_KEY = "__kardleaf_all_notes__"
class MainViewModel(
    internal val repository: RoomNoteRepository,
    private val metadataManager: MetadataManager,
    private val prefsManager: PrefsManager,
) : ViewModel() {
    private val editorViewModel = EditorViewModel(repository, viewModelScope)
    private val dashboardViewModel = DashboardViewModel(prefsManager)
    private var notesRawEmissionCount = 0
    private var uiItemsEmissionCount = 0

    private fun logStartupPerf(message: String) {
        KardLeafLog.d(STARTUP_PERF_TRACE_TAG, message)
    }

    private inline fun logCustomSortTrace(message: () -> String) {
        if (KardLeafLog.isEnabled(CUSTOM_SORT_TRACE_TAG)) {
            KardLeafLog.d(CUSTOM_SORT_TRACE_TAG, message())
        }
    }

    private inline fun logCustomSortFlash(message: () -> String) {
        if (KardLeafLog.isEnabled(CUSTOM_SORT_FLASH_TAG)) {
            KardLeafLog.d(CUSTOM_SORT_FLASH_TAG, message())
        }
    }

    private inline fun logFolderNavigationTrace(message: () -> String) {
        if (KardLeafLog.isEnabled(FOLDER_NAVIGATION_TRACE_TAG)) {
            KardLeafLog.d(FOLDER_NAVIGATION_TRACE_TAG, message())
        }
    }

    private data class SortSettings(
        val order: PrefsManager.SortOrder,
        val direction: PrefsManager.SortDirection,
        val trashOrder: PrefsManager.TrashSortOrder,
    )

    private fun normalizeFolderPath(path: String): String = dashboardViewModel.normalizePath(path)

    private fun hiddenFolderPaths(): Set<String> = dashboardViewModel.hiddenFolderPaths()

    private fun isHiddenFolderPath(
        folder: String,
        hiddenFolders: Set<String> = hiddenFolderPaths(),
    ): Boolean = dashboardViewModel.isHiddenFolderPath(folder, hiddenFolders)

    private fun List<Note>.withoutHiddenFolders(
        hiddenFolders: Set<String> = hiddenFolderPaths(),
    ): List<Note> =
        dashboardViewModel.withoutHiddenFolders(this, hiddenFolders)

    private fun normalizeNotePath(path: String): String = dashboardViewModel.normalizePath(path)

    private fun customSortPathSummary(paths: Collection<String>, limit: Int = 5): String =
        dashboardViewModel.customSortPathSummary(paths, limit)

    private fun customSortNoteSummary(notes: Collection<Note>, limit: Int = 5): String =
        dashboardViewModel.customSortNoteSummary(notes, limit)

    private fun customSortUiItemSummary(items: Collection<DashboardUiItem>, limit: Int = 5): String =
        dashboardViewModel.customSortUiItemSummary(items, limit)

    private fun sortByCustomFolderOrder(
        notes: List<Note>,
        folder: String,
    ): List<Note> = dashboardViewModel.sortByCustomFolderOrder(notes, folder)

    private data class SearchIndex(
        val request: SearchRequest,
        val histories: List<NoteHistory>,
        val noteMatches: Map<String, NoteSearchMatch>,
    )

    private data class SearchRequest(
        val query: String = "",
        val options: NoteSearchOptions = NoteSearchOptions(),
    ) {
        val isActive: Boolean
            get() = query.isNotEmpty() || options.hasMetadataFilters
    }

    data class EditorSearchJump(
        val requestId: Long,
        val noteId: String,
        val query: String,
        val preferredStart: Int = -1,
        val options: NoteSearchOptions = NoteSearchOptions(),
        val scope: String? = null,
    )

    sealed interface WikilinkPrompt {
        data class Unresolved(val target: String, val sourcePath: String) : WikilinkPrompt

        data class Ambiguous(
            val target: String,
            val sourcePath: String,
            val candidates: List<RoomNoteRepository.WikilinkCandidate>,
        ) : WikilinkPrompt
    }

    private data class DashboardSearchMatches(
        val query: String = "",
        val options: NoteSearchOptions = NoteSearchOptions(),
        val matchesByNoteId: Map<String, SearchMatch> = emptyMap(),
    )

    private val dashboardSearchMatches = MutableStateFlow(DashboardSearchMatches())
    private val _pendingEditorSearchJump = MutableStateFlow<EditorSearchJump?>(null)
    val pendingEditorSearchJump: StateFlow<EditorSearchJump?> = _pendingEditorSearchJump.asStateFlow()
    private val _pendingEditorEditNoteId = MutableStateFlow<String?>(null)
    val pendingEditorEditNoteId: StateFlow<String?> = _pendingEditorEditNoteId.asStateFlow()
    private val _wikilinkPrompt = MutableStateFlow<WikilinkPrompt?>(null)
    val wikilinkPrompt: StateFlow<WikilinkPrompt?> = _wikilinkPrompt.asStateFlow()
    private var editorSearchJumpRequestId = 0L

    internal sealed interface PendingNoteUndo {
        data class Restore(val noteIds: List<String>) : PendingNoteUndo

        data class MoveBack(val moves: List<RoomNoteRepository.MovedNotePath>) : PendingNoteUndo
    }

    internal var pendingNoteUndo: PendingNoteUndo? = null
        private set
    private var pendingNoteUndoJob: Job? = null

    sealed interface NoteFilter {
        object All : NoteFilter

        object Recent : NoteFilter

        object Favorites : NoteFilter

        object QuickNotes : NoteFilter

        data class Random(val seed: Long = System.nanoTime()) : NoteFilter

        data class Label(val name: String, val recursive: Boolean = false) : NoteFilter

        data class YamlTag(val name: String) : NoteFilter

        object Archive : NoteFilter

        object Trash : NoteFilter
    }

    private fun customSortStorageKeyFor(filter: NoteFilter): String? =
        when (filter) {
            NoteFilter.All -> ALL_NOTES_CUSTOM_SORT_KEY
            is NoteFilter.Label -> filter.name.takeIf { !filter.recursive && it.isNotBlank() }
            else -> null
        }

    private fun customSortLogNameFor(filter: NoteFilter, key: String): String =
        if (filter is NoteFilter.All) "全部笔记" else key

    sealed interface Screen {
        object Dashboard : Screen

        object Dates : Screen

        object Images : Screen

        object Tags : Screen

        object Tasks : Screen

        object RelationshipGraph : Screen

        object Settings : Screen
    }

    private val _currentScreen = dashboardViewModel.currentScreen
    val currentScreen: StateFlow<Screen> = _currentScreen.asStateFlow()

    private val _openSearchRequest = dashboardViewModel.openSearchRequest
    val openSearchRequest: StateFlow<Long> = _openSearchRequest.asStateFlow()

    fun navigateTo(screen: Screen) = dashboardViewModel.navigateTo(screen)

    fun requestOpenSearch() = dashboardViewModel.requestOpenSearch()

    private val _currentFilter = MutableStateFlow<NoteFilter>(restoreLastFilter(prefsManager))
    val currentFilter: StateFlow<NoteFilter> = _currentFilter.asStateFlow()

    private val _sortOrder = MutableStateFlow(prefsManager.getSortOrder())
    val sortOrder: StateFlow<PrefsManager.SortOrder> = _sortOrder.asStateFlow()

    private val _sortDirection = MutableStateFlow(prefsManager.getSortDirection())
    val sortDirection: StateFlow<PrefsManager.SortDirection> = _sortDirection.asStateFlow()

    private val _folderSortVersion = MutableStateFlow(0)
    val folderSortVersion: StateFlow<Int> = _folderSortVersion.asStateFlow()

    private val _customSortDragModeEnabled = MutableStateFlow(false)
    val customSortDragModeEnabled: StateFlow<Boolean> = _customSortDragModeEnabled.asStateFlow()

    private val _folderManagerOrderVersion = MutableStateFlow(0)
    val folderManagerOrderVersion: StateFlow<Int> = _folderManagerOrderVersion.asStateFlow()

    private val _viewMode = MutableStateFlow(prefsManager.getViewMode())
    val viewMode: StateFlow<PrefsManager.ViewMode> = _viewMode.asStateFlow()

    private val _trashSortOrder = MutableStateFlow(prefsManager.getTrashSortOrder())
    val trashSortOrder: StateFlow<PrefsManager.TrashSortOrder> = _trashSortOrder.asStateFlow()

    private val _cardDensity = MutableStateFlow(prefsManager.getCardDensity())
    val cardDensity: StateFlow<PrefsManager.CardDensity> = _cardDensity.asStateFlow()

    private val _showYamlTagsOnLooseCards = MutableStateFlow(prefsManager.isLooseCardYamlTagsVisible())
    val showYamlTagsOnLooseCards: StateFlow<Boolean> = _showYamlTagsOnLooseCards.asStateFlow()

    private val _showModifiedDateOnCards = MutableStateFlow(prefsManager.isModifiedDateOnCardsVisible())
    val showModifiedDateOnCards: StateFlow<Boolean> = _showModifiedDateOnCards.asStateFlow()

    private val _cardModifiedDateFormat = MutableStateFlow(prefsManager.getCardModifiedDateFormat())
    val cardModifiedDateFormat: StateFlow<String> = _cardModifiedDateFormat.asStateFlow()

    private val _showNoteTitleOnCards = MutableStateFlow(prefsManager.isNoteTitleOnCardsVisible())
    val showNoteTitleOnCards: StateFlow<Boolean> = _showNoteTitleOnCards.asStateFlow()

    private val _showDateFilenameTitleOnCards = MutableStateFlow(prefsManager.isDateFilenameTitleOnCardsVisible())
    val showDateFilenameTitleOnCards: StateFlow<Boolean> = _showDateFilenameTitleOnCards.asStateFlow()

    private val _customHiddenFilenamePatterns = MutableStateFlow(prefsManager.getCustomHiddenFilenamePatterns())
    val customHiddenFilenamePatterns: StateFlow<List<String>> = _customHiddenFilenamePatterns.asStateFlow()

    private val _selectionToolbarItemOrder = MutableStateFlow(prefsManager.getSelectionToolbarItemOrder())
    val selectionToolbarItemOrder: StateFlow<List<PrefsManager.SelectionToolbarItemId>> = _selectionToolbarItemOrder.asStateFlow()

    private val _selectionToolbarMoreItems = MutableStateFlow(prefsManager.getSelectionToolbarMoreItems())
    val selectionToolbarMoreItems: StateFlow<Set<PrefsManager.SelectionToolbarItemId>> = _selectionToolbarMoreItems.asStateFlow()

    private val _selectionToolbarHiddenItems = MutableStateFlow(prefsManager.getSelectionToolbarHiddenItems())
    val selectionToolbarHiddenItems: StateFlow<Set<PrefsManager.SelectionToolbarItemId>> = _selectionToolbarHiddenItems.asStateFlow()

    private val _homeActionStyle = MutableStateFlow(prefsManager.getHomeActionStyle())
    val homeActionStyle: StateFlow<PrefsManager.HomeActionStyle> = _homeActionStyle.asStateFlow()

    private val _homeBottomToolbarItemOrder = MutableStateFlow(prefsManager.getHomeBottomToolbarItemOrder())
    val homeBottomToolbarItemOrder: StateFlow<List<PrefsManager.HomeBottomToolbarItemId>> = _homeBottomToolbarItemOrder.asStateFlow()

    private val _homeBottomToolbarHiddenItems = MutableStateFlow(prefsManager.getHomeBottomToolbarHiddenItems())
    val homeBottomToolbarHiddenItems: StateFlow<Set<PrefsManager.HomeBottomToolbarItemId>> = _homeBottomToolbarHiddenItems.asStateFlow()

    private val _homeBottomToolbarButtonSizeDp = MutableStateFlow(prefsManager.getHomeBottomToolbarButtonSizeDp())
    val homeBottomToolbarButtonSizeDp: StateFlow<Int> = _homeBottomToolbarButtonSizeDp.asStateFlow()

    val yamlTags: StateFlow<List<String>> =
        repository.getYamlTags().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchOptions = MutableStateFlow(NoteSearchOptions())
    val searchOptions: StateFlow<NoteSearchOptions> = _searchOptions.asStateFlow()

    private val _isSearchEverywhere = MutableStateFlow(false)
    val isSearchEverywhere: StateFlow<Boolean> = _isSearchEverywhere.asStateFlow()

    private val _hiddenFoldersVersion = MutableStateFlow(0)

    val allNotes: Flow<List<Note>> =
        combine(repository.getAllNotesWithArchive(), _hiddenFoldersVersion) { notes, _ ->
            notes.withoutHiddenFolders(hiddenFolderPaths())
        }.distinctUntilChanged()
    val allNotesIncludingHidden: Flow<List<Note>> = repository.getAllNotesWithArchive()
    val libraryCharacterCount: StateFlow<Long?> = repository.libraryCharacterCount

    @OptIn(kotlinx.coroutines.FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val searchRequest: StateFlow<SearchRequest> =
        combine(_searchQuery, _searchOptions, ::SearchRequest)
            .debounce(300L)
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SearchRequest())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val searchIndex: StateFlow<SearchIndex> =
        searchRequest
            .flatMapLatest { request ->
                val histories =
                    if (request.query.isBlank() || request.options != NoteSearchOptions()) {
                        flowOf(emptyList())
                    } else {
                        repository.searchHistoryPreview(request.query)
                    }
                val noteMatches =
                    if (request.isActive) {
                        repository.searchNoteMatches(request.query, request.options)
                    } else {
                        flowOf(emptyList())
                    }
                combine(histories, noteMatches) { historyResults, noteResults ->
                    if (request.isActive) {
                        KardLeafLog.d(
                            SEARCH_TRACE_TAG,
                            "search index ready ${SearchQueryUtils.describeForLog(request.query)} options=${request.options} " +
                                "historyRows=${historyResults.size} historyPreviewLimited=${historyResults.count { it.content.length >= DASHBOARD_NOTE_PREVIEW_LIMIT }} " +
                                "noteRows=${noteResults.size} noteRowsWithoutOffset=${noteResults.count { it.startOffset < 0 }}",
                        )
                    }
                    SearchIndex(request, historyResults, noteResults.associateBy { it.noteId })
                }
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                SearchIndex(SearchRequest(), emptyList(), emptyMap()),
            )

    private fun buildDashboardSearchMatches(
        notes: List<Note>,
        request: SearchRequest,
        index: SearchIndex,
    ): Map<String, SearchMatch> {
        if (!request.isActive || notes.isEmpty()) return emptyMap()
        val matches = LinkedHashMap<String, SearchMatch>(notes.size)
        val canUsePreviewFallback =
            request.options == NoteSearchOptions()
        var indexedCount = 0
        var fallbackChecked = 0
        var historyScopeCount = 0
        var unpositionedCount = 0
        notes.forEach { note ->
            val indexedMatch = index.takeIf { it.request == request }?.noteMatches?.get(note.id)
            if (indexedMatch != null) {
                indexedCount++
            } else if (canUsePreviewFallback) {
                fallbackChecked++
            }
            val match =
                indexedMatch?.toDashboardSearchMatch()
                    ?: if (canUsePreviewFallback) {
                        findSearchMatch(
                            note,
                            request.query,
                            index.takeIf { it.request == request }?.histories.orEmpty(),
                            request.options,
                        )
                    } else {
                        null
                    }
            if (match != null) {
                if (match.scope == "历史版本") historyScopeCount++
                if (match.startOffset < 0) unpositionedCount++
                matches[note.id] = match.copy(query = request.query, options = request.options)
            }
        }
        KardLeafLog.d(
            SEARCH_TRACE_TAG,
            "dashboard search result ${SearchQueryUtils.describeForLog(request.query)} options=${request.options} " +
                "candidates=${notes.size} matched=${matches.size} indexed=$indexedCount fallbackChecked=$fallbackChecked " +
                "historyScope=$historyScopeCount unpositioned=$unpositionedCount",
        )
        return matches
    }

    private val sortSettings =
        combine(
            _sortOrder,
            _sortDirection,
            _trashSortOrder,
            _folderSortVersion,
            _hiddenFoldersVersion,
        ) { order, direction, trashOrder, _, _ ->
            SortSettings(order, direction, trashOrder)
        }

    val currentFolderSortSettings: StateFlow<PrefsManager.FolderSortSettings?> =
        combine(
            _currentFilter,
            _folderSortVersion,
        ) { filter, _ ->
            customSortStorageKeyFor(filter)?.let { prefsManager.getFolderSortSettings(it) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _pendingDeleteIds = MutableStateFlow<Set<String>>(emptySet())
    val pendingDeleteIds: StateFlow<Set<String>> = _pendingDeleteIds.asStateFlow()

    private suspend fun releasePendingDeleteIdsAfterDatabaseUpdate(
        requestedIds: Set<String>,
        successIds: Set<String>,
        deleteForever: Boolean,
    ) {
        if (successIds.isNotEmpty()) {
            val updatedNotes = if (deleteForever) repository.getTrashedNotes() else repository.getAllNotesWithArchive()
            runCatching { updatedNotes.first { notes -> notes.none { it.id in successIds } } }
        }
        _pendingDeleteIds.update { it - requestedIds }
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val _notesRaw: StateFlow<List<Note>> =
        combine(
            _currentFilter.flatMapLatest { filter ->
                when (filter) {
                    is NoteFilter.All -> repository.getAllNotes()
                    is NoteFilter.Recent -> repository.getAllNotes()
                    is NoteFilter.Favorites -> repository.getFavoriteNotes()
                    is NoteFilter.QuickNotes -> combine(
                        repository.getNotesByFolder(PrefsManager.DEFAULT_QUICK_NOTE_FOLDER_NAME),
                        repository.getNotesByFolder(PrefsManager.LEGACY_DRAFT_FOLDER_NAME),
                    ) { quickNotes, legacyDrafts ->
                        (quickNotes + legacyDrafts).distinctBy { it.id }
                    }
                    is NoteFilter.Random -> repository.getAllNotes()
                    is NoteFilter.Label ->
                        if (filter.recursive) {
                            repository.getNotesByFolderRecursive(filter.name)
                        } else {
                            repository.getNotesByFolder(filter.name)
                        }
                    is NoteFilter.YamlTag -> repository.getNotesByYamlTag(filter.name)
                    is NoteFilter.Archive -> repository.getArchivedNotes()
                    is NoteFilter.Trash -> repository.getTrashedNotes()
                }
            },
            repository.getAllNotesWithArchive(),
            searchIndex,
            sortSettings,
            searchRequest,
        ) { notesList, allNotesList, index, sorting, request ->
            val mapStartMs = SystemClock.elapsedRealtime()
            val query = request.query
            val currentFilterValue = _currentFilter.value
            val hiddenFolders = hiddenFolderPaths()
            val visibleNotesList =
                if (currentFilterValue is NoteFilter.Trash || currentFilterValue is NoteFilter.QuickNotes) {
                    notesList
                } else {
                    notesList.withoutHiddenFolders(hiddenFolders)
                }
            val visibleAllNotesList = allNotesList.withoutHiddenFolders(hiddenFolders)
            val searchMatchesForResult: Map<String, SearchMatch>
            val searched =
                if (!request.isActive) {
                    _isSearchEverywhere.value = false
                    searchMatchesForResult = emptyMap()
                    visibleNotesList
                } else {
                    val currentMatches = buildDashboardSearchMatches(visibleNotesList, request, index)
                    val filteredResults = visibleNotesList.filter { it.id in currentMatches }

                    if (filteredResults.isEmpty() && currentFilterValue !is NoteFilter.Trash) {
                        val globalMatches = buildDashboardSearchMatches(visibleAllNotesList, request, index)
                        val globalResults = visibleAllNotesList.filter { it.id in globalMatches }
                        _isSearchEverywhere.value = globalResults.isNotEmpty()
                        searchMatchesForResult = globalMatches
                        globalResults
                    } else {
                        _isSearchEverywhere.value = false
                        searchMatchesForResult = currentMatches
                        filteredResults
                    }
                }
            dashboardSearchMatches.value = DashboardSearchMatches(
                query = query,
                options = request.options,
                matchesByNoteId = searchMatchesForResult,
            )

            val folderFilter = currentFilterValue as? NoteFilter.Label
            val customSortKey = customSortStorageKeyFor(currentFilterValue)
            val customSortSettings = customSortKey?.let { prefsManager.getFolderSortSettings(it) }
            val customSortName = customSortKey?.let { customSortLogNameFor(currentFilterValue, it) }
            val effectiveSortOrder =
                if (customSortKey == null && sorting.order == PrefsManager.SortOrder.CUSTOM) {
                    PrefsManager.SortOrder.DATE_MODIFIED
                } else {
                    customSortSettings?.order ?: sorting.order
                }
            val effectiveSortDirection = customSortSettings?.direction ?: sorting.direction
            val useCustomSort = customSortKey != null && effectiveSortOrder == PrefsManager.SortOrder.CUSTOM
            logCustomSortFlash {
                "notesRaw beforeSort filter=$currentFilterValue customTarget=$customSortName recursive=${folderFilter?.recursive} " +
                    "settings=$customSortSettings effective=$effectiveSortOrder/$effectiveSortDirection useCustom=$useCustomSort queryBlank=${query.isBlank()} searched=${customSortNoteSummary(searched)} sortVersion=${_folderSortVersion.value}"
            }

            val sorted =
                if (currentFilterValue is NoteFilter.Random) {
                    searched.shuffled(kotlin.random.Random(currentFilterValue.seed))
                } else if (currentFilterValue is NoteFilter.Recent) {
                    searched.sortedBy { it.lastModified }
                } else if (currentFilterValue is NoteFilter.Trash) {
                    when (sorting.trashOrder) {
                        PrefsManager.TrashSortOrder.FILE_NAME -> searched.sortedBy { it.file.name.lowercase() }
                        PrefsManager.TrashSortOrder.DELETED_TIME -> searched.sortedBy { it.deletedAt ?: it.lastModified }
                    }
                } else if (useCustomSort && customSortKey != null) {
                    sortByCustomFolderOrder(searched, customSortKey)
                } else {
                    when (effectiveSortOrder) {
                        PrefsManager.SortOrder.DATE_MODIFIED,
                        PrefsManager.SortOrder.CUSTOM -> searched.sortedBy { it.lastModified }
                        PrefsManager.SortOrder.DATE_CREATED -> searched.sortedBy { it.createdAt }
                        PrefsManager.SortOrder.TITLE -> searched.sortedBy { it.title.lowercase() }
                    }
                }

            val directed =
                if (currentFilterValue is NoteFilter.Random) {
                    sorted
                } else if (!useCustomSort && (currentFilterValue is NoteFilter.Recent || effectiveSortDirection == PrefsManager.SortDirection.DESCENDING)) {
                    sorted.reversed()
                } else {
                    sorted
                }

            val result = if (currentFilterValue is NoteFilter.Random) directed else directed.sortedByDescending { it.isPinned }
            logCustomSortFlash {
                "notesRaw result filter=$currentFilterValue useCustom=$useCustomSort sorted=${customSortNoteSummary(sorted)} directed=${customSortNoteSummary(directed)} result=${customSortNoteSummary(result)}"
            }
            val elapsedMs = SystemClock.elapsedRealtime() - mapStartMs
            notesRawEmissionCount += 1
            if (notesRawEmissionCount <= 20 || elapsedMs >= 16L || query.isNotBlank()) {
                logStartupPerf(
                    "notesRaw emit#$notesRawEmissionCount filter=$currentFilterValue queryLen=${query.length} " +
                        "input=${notesList.size} all=${allNotesList.size} result=${result.size} elapsed=${elapsedMs}ms " +
                        "thread=${Thread.currentThread().name}",
                )
            }
            result
        }
            .flowOn(Dispatchers.Default)
            .combine(_pendingDeleteIds) { notes, pendingIds ->
                if (pendingIds.isEmpty()) notes else notes.filter { it.id !in pendingIds }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Public notes StateFlow; the loading flag is driven by setRootFolder/refreshNotes, not the Flow mapper.
    val notes: StateFlow<List<Note>> = _notesRaw

    val uiItems: StateFlow<List<DashboardUiItem>> =
        combine(
            notes,
            _currentFilter,
            _isSearchEverywhere,
            searchRequest,
            dashboardSearchMatches,
        ) { notesList, filter, isGlobalSearch, request, searchMatchesState ->
            val mapStartMs = SystemClock.elapsedRealtime()
            val query = request.query
            val list = mutableListOf<DashboardUiItem>()
            val usedKeys = mutableSetOf<String>()
            val searchMatches =
                if (searchMatchesState.query == query && searchMatchesState.options == request.options) {
                    searchMatchesState.matchesByNoteId
                } else {
                    emptyMap()
                }

            fun addUnique(item: DashboardUiItem) {
                if (usedKeys.add(item.key)) {
                    list.add(item)
                }
            }

            if (isGlobalSearch) {
                addUnique(DashboardUiItem.HeaderItem(DashboardUiItem.HeaderType.SEARCH_EVERYWHERE))
                notesList.forEach {
                    addUnique(DashboardUiItem.NoteItem(it, searchMatches[it.id]))
                }
            } else if (request.isActive) {
                addUnique(DashboardUiItem.HeaderItem(DashboardUiItem.HeaderType.SEARCH_RESULTS))
                notesList.forEach {
                    addUnique(DashboardUiItem.NoteItem(it, searchMatches[it.id]))
                }
            } else if (
                filter is NoteFilter.Trash ||
                filter is NoteFilter.Archive ||
                filter is NoteFilter.Recent ||
                filter is NoteFilter.Favorites ||
                filter is NoteFilter.QuickNotes ||
                filter is NoteFilter.Random ||
                filter is NoteFilter.YamlTag
            ) {
                notesList.forEach { addUnique(DashboardUiItem.NoteItem(it)) }
            } else {
                val pinned = mutableListOf<Note>()
                val others = mutableListOf<Note>()
                val archived = mutableListOf<Note>()
                notesList.forEach { note ->
                    when {
                        note.isArchived -> archived += note
                        note.isPinned -> pinned += note
                        else -> others += note
                    }
                }
                val showSeparator = filter is NoteFilter.Label

                if (pinned.isNotEmpty()) {
                    addUnique(DashboardUiItem.HeaderItem(DashboardUiItem.HeaderType.PINNED))
                    pinned.forEach { addUnique(DashboardUiItem.NoteItem(it)) }
                }

                if (pinned.isNotEmpty() && others.isNotEmpty()) {
                    addUnique(DashboardUiItem.HeaderItem(DashboardUiItem.HeaderType.OTHERS))
                }
                others.forEach { addUnique(DashboardUiItem.NoteItem(it)) }

                if (archived.isNotEmpty() && showSeparator) {
                    addUnique(DashboardUiItem.HeaderItem(DashboardUiItem.HeaderType.ARCHIVED))
                    archived.forEach { addUnique(DashboardUiItem.NoteItem(it)) }
                }
            }
            addUnique(DashboardUiItem.SpacerItem)
            logCustomSortFlash {
                "uiItems build filter=$filter queryBlank=${query.isBlank()} global=$isGlobalSearch notes=${customSortNoteSummary(notesList)} result=${customSortUiItemSummary(list)}"
            }
            val elapsedMs = SystemClock.elapsedRealtime() - mapStartMs
            uiItemsEmissionCount += 1
            if (uiItemsEmissionCount <= 20 || elapsedMs >= 16L || query.isNotBlank()) {
                logStartupPerf(
                    "uiItems emit#$uiItemsEmissionCount filter=$filter queryLen=${query.length} global=$isGlobalSearch " +
                        "notes=${notesList.size} items=${list.size} elapsed=${elapsedMs}ms thread=${Thread.currentThread().name}",
                )
            }
            list
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @Volatile private var activeEditorSaves = 0
    private val pendingExitSaves = mutableMapOf<Pair<String?, String>, CompletableDeferred<Note?>>()
    private class FailedExitSave(val root: String?, val note: Note, val oldFile: java.io.File?)
    private val failedExitSaves = mutableStateListOf<FailedExitSave>()
    internal val hasFailedExitSave get() = failedExitSaves.any { it.root == prefsManager.getRootUri() }
    internal val editorBusy: Boolean
        get() = isEditorOpen.value || isOpeningNoteContent.value || editorDirty.value || activeEditorSaves > 0 || hasFailedExitSave

    internal val folderLocks = FolderLocks(
        repository, prefsManager, viewModelScope,
        readyToChange = {
            !editorBusy &&
                !isLoading.value && !_isImportingLibrary.value && currentScreen.value != Screen.Tasks
        },
        onRelock = {
            clearSelection()
            clearSearch()
            pendingNoteUndo = null
            _wikilinkPrompt.value = null
            if (markorRequest.value?.let { !it.folder && FolderLock.contains(it.path) } == true) markorRequest.value = null
            if (!isEditorOpen.value) {
                openNoteRequestVersion++
                _isOpeningNoteContent.value = false
                if (_currentFilter.value !is NoteFilter.Label) setFilter(NoteFilter.All)
                navigateTo(Screen.Dashboard)
            }
            isEditorOpen.value
        },
        onMoved = { old, destination ->
            _tempLabels.update { labels -> labels.filterNot { it == old || it.startsWith("$old/") }.toSet() }
            clearSelection()
            clearSearch()
            pendingNoteUndo = null
            val filter = _currentFilter.value as? NoteFilter.Label
            if (filter != null && (filter.name == old || filter.name.startsWith("$old/"))) {
                setFilter(NoteFilter.Label(remapTreePath(filter.name, old, destination)))
            }
            _folderManagerOrderVersion.value++
        },
    )

    private val _tempLabels = MutableStateFlow<Set<String>>(emptySet())

    val allLabels: StateFlow<List<String>> =
        combine(repository.getLabels(), _tempLabels) { dbLabels, tempLabels ->
            (dbLabels + tempLabels).distinct().sortedBy(FolderLock::displayPath)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val labels: StateFlow<List<String>> =
        combine(allLabels, _hiddenFoldersVersion) { paths, _ ->
            val hiddenFolders = hiddenFolderPaths()
            paths.filterNot { FolderLock.inPrivateFolder(it) || isHiddenFolderPath(it, hiddenFolders) }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val childFolders: StateFlow<List<String>> =
        combine(
            labels,
            _currentFilter,
        ) { folders, filter ->
            val currentPath = (filter as? NoteFilter.Label)?.name.orEmpty()
            val prefix = currentPath.takeIf { it.isNotBlank() }?.let { "$it/" }.orEmpty()
            folders
                .asSequence()
                .filter { it.startsWith(prefix) && it != currentPath }
                .map { it.removePrefix(prefix) }
                .filter { it.isNotBlank() && !it.contains("/") }
                .sorted()
                .toList()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val initialPermissionNeeded = prefsManager.getRootUri() == null
    private val _isPermissionNeeded = MutableStateFlow(initialPermissionNeeded)
    val isPermissionNeeded: StateFlow<Boolean> = _isPermissionNeeded.asStateFlow()

    private val _currentNote = MutableStateFlow<Note?>(null)
    val currentNote: StateFlow<Note?> = _currentNote.asStateFlow()

    private val _externalNoteDraft = MutableStateFlow<KardLeafCustomFeatures.ExternalNoteDraft?>(null)
    val externalNoteDraft: StateFlow<KardLeafCustomFeatures.ExternalNoteDraft?> = _externalNoteDraft.asStateFlow()

    private val _isEditorOpen = MutableStateFlow(false)
    val isEditorOpen: StateFlow<Boolean> = _isEditorOpen.asStateFlow()

    private val _syncApplying = MutableStateFlow(false)
    val syncApplying: StateFlow<Boolean> = _syncApplying.asStateFlow()

    private suspend fun beginSyncApply() = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
        check(!editorBusy && !_isImportingLibrary.value && _currentScreen.value != Screen.Tasks) {
            "请先关闭编辑器或任务页面，再接收同步文件"
        }
        _syncApplying.value = true
        externalRefreshJob?.cancel()
    }

    internal fun syncRoot(root: String) = repository.syncRoot(root)

    internal suspend fun withSyncLocalAccess(applying: Boolean, block: suspend () -> Unit) {
        if (applying) beginSyncApply()
        try {
            val dispatcher = if (applying) Dispatchers.IO + kotlinx.coroutines.NonCancellable else Dispatchers.IO
            kotlinx.coroutines.withContext(dispatcher) { repository.withSyncFileAccess(applying, block) }
        } finally {
            if (applying) kotlinx.coroutines.withContext(Dispatchers.Main.immediate + kotlinx.coroutines.NonCancellable) { _syncApplying.value = false }
        }
    }

    internal suspend fun refreshAfterSync(writtenNames: Set<String>, restoreViewport: Boolean): RefreshResult {
        val viewport = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            if (editorBusy) throw com.kangle.kardleaf.data.sync.SavePending()
            if (restoreViewport) captureDashboardViewport() else null
        }
        val result = kotlinx.coroutines.withContext(Dispatchers.IO) { repository.refreshAfterSync(writtenNames) }
        if (!result.success) return result
        // Task reconciliation may write Markdown. Recheck the editor after indexing.
        beginSyncApply()
        try {
            kotlinx.coroutines.withContext(Dispatchers.IO) { repository.refreshTasksAfterSync() }
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                if (viewport != null && _currentScreen.value == Screen.Dashboard && !editorBusy) {
                    applyRefreshViewportPolicy(NoteRefreshReason.EXTERNAL_OBSERVER, viewport, result)
                }
            }
            return result
        } finally {
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate + kotlinx.coroutines.NonCancellable) { _syncApplying.value = false }
        }
    }

    private val _isOpeningNoteContent = MutableStateFlow(false)
    val isOpeningNoteContent: StateFlow<Boolean> = _isOpeningNoteContent.asStateFlow()

    private val _isShowingPartialLargeNote = MutableStateFlow(false)
    val isShowingPartialLargeNote: StateFlow<Boolean> = _isShowingPartialLargeNote.asStateFlow()
    private var pendingLargeFullNote: Note? = null

    // 编辑器是否有未保存的修改；用于判断外部文件变化时是否触发冲突提醒
    private val _editorDirty = MutableStateFlow(false)
    val editorDirty: StateFlow<Boolean> = _editorDirty.asStateFlow()

    // 外部冲突笔记：当编辑器有未保存修改且外部也修改了同一文件时，暂存外部版本供用户选择
    private val _externalConflict = MutableStateFlow<Note?>(null)
    val externalConflict: StateFlow<Note?> = _externalConflict.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> =
        combine(_isLoading, repository.isIndexing) { isLoading, isIndexing -> isLoading || isIndexing }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _isImportingLibrary = MutableStateFlow(false)
    val isImportingLibrary: StateFlow<Boolean> = _isImportingLibrary.asStateFlow()

    private val _isVaultSwitchRefreshing = MutableStateFlow(false)
    val isVaultSwitchRefreshing: StateFlow<Boolean> = _isVaultSwitchRefreshing.asStateFlow()

    private val _dashboardScrollIntent = MutableStateFlow<DashboardScrollIntent?>(null)
    internal val dashboardScrollIntent: StateFlow<DashboardScrollIntent?> = _dashboardScrollIntent.asStateFlow()
    private val _dashboardUserScrollVersion = MutableStateFlow(0L)
    internal val dashboardUserScrollVersion: StateFlow<Long> = _dashboardUserScrollVersion.asStateFlow()
    private var dashboardViewportAtTop = true
    private var nextDashboardScrollIntentId = 0L
    private var externalRefreshJob: Job? = null
    internal var openNoteRequestVersion = 0
        private set
    private var editorRevision = 0L
    private var lastOpenNoteShownAtMs = 0L
    private var lastOpenNoteShownPath: String? = null

    private data class DashboardViewportSnapshot(
        val filter: NoteFilter,
        val searchActive: Boolean,
        val userScrollVersion: Long,
        val atTop: Boolean,
    )

    internal fun updateDashboardViewport(
        atTop: Boolean,
        userScrollStarted: Boolean,
    ) {
        dashboardViewportAtTop = atTop
        if (userScrollStarted) {
            invalidateDashboardScrollIntent()
        }
    }

    private fun invalidateDashboardScrollIntent() {
        _dashboardUserScrollVersion.value += 1L
        _dashboardScrollIntent.value = null
    }

    internal fun consumeDashboardScrollIntent(id: Long) {
        if (_dashboardScrollIntent.value?.id == id) {
            _dashboardScrollIntent.value = null
        }
    }

    private fun requestDashboardScroll(
        reason: DashboardScrollReason,
        action: DashboardScrollAction,
        targetPath: String? = null,
        waitForEditorClose: Boolean = false,
        requiredUserScrollVersion: Long? = null,
    ) {
        if (_currentScreen.value != Screen.Dashboard) return
        val intent =
            DashboardScrollIntent(
                id = ++nextDashboardScrollIntentId,
                reason = reason,
                action = action,
                targetFilter = _currentFilter.value,
                targetSearchActive = isDashboardSearchActive(),
                targetPath = targetPath,
                waitForEditorClose = waitForEditorClose,
                requiredUserScrollVersion = requiredUserScrollVersion,
            )
        _dashboardScrollIntent.value = intent
        KardLeafLog.d(KardLeafLogTags.DASHBOARD_SCROLL, "request intent=$intent")
    }

    private fun captureDashboardViewport(): DashboardViewportSnapshot? {
        if (_currentScreen.value != Screen.Dashboard || _isEditorOpen.value) return null
        return DashboardViewportSnapshot(
            filter = _currentFilter.value,
            searchActive = isDashboardSearchActive(),
            userScrollVersion = _dashboardUserScrollVersion.value,
            atTop = dashboardViewportAtTop,
        )
    }

    private fun isDashboardSearchActive(): Boolean =
        _searchQuery.value.isNotEmpty() || _searchOptions.value.hasMetadataFilters

    private fun currentDashboardSort(): Pair<PrefsManager.SortOrder, PrefsManager.SortDirection> {
        val customSortKey = customSortStorageKeyFor(_currentFilter.value)
        val settings = customSortKey?.let(prefsManager::getFolderSortSettings)
        val order = settings?.order ?: _sortOrder.value
        val effectiveOrder =
            if (customSortKey == null && order == PrefsManager.SortOrder.CUSTOM) {
                PrefsManager.SortOrder.DATE_MODIFIED
            } else {
                order
            }
        return effectiveOrder to (settings?.direction ?: _sortDirection.value)
    }

    private fun requestDashboardTopIfSortChanged(
        previous: Pair<PrefsManager.SortOrder, PrefsManager.SortDirection>,
    ) {
        if (previous == currentDashboardSort()) return
        requestDashboardScroll(
            reason = DashboardScrollReason.SORT_CHANGED,
            action = DashboardScrollAction.TOP,
            requiredUserScrollVersion = _dashboardUserScrollVersion.value,
        )
    }

    private fun applyRefreshViewportPolicy(
        reason: NoteRefreshReason,
        snapshot: DashboardViewportSnapshot?,
        result: RefreshResult,
        forceTop: Boolean = false,
        changedOutsideScan: Boolean = false,
    ) {
        val shouldKeepTop = forceTop || (snapshot?.atTop == true && (result.changed || changedOutsideScan))
        if (!result.success || snapshot == null || !shouldKeepTop) {
            return
        }
        val scrollReason =
            when (reason) {
                NoteRefreshReason.LOCAL -> return
                NoteRefreshReason.USER_PULL_REFRESH -> DashboardScrollReason.USER_PULL_REFRESH
                NoteRefreshReason.COLD_START_REFRESH -> DashboardScrollReason.COLD_START_REFRESH
                NoteRefreshReason.VAULT_SWITCH_REFRESH -> DashboardScrollReason.VAULT_SWITCH_REFRESH
                NoteRefreshReason.RESUME_REFRESH -> DashboardScrollReason.RESUME_REFRESH
                NoteRefreshReason.EXTERNAL_OBSERVER -> DashboardScrollReason.EXTERNAL_OBSERVER
            }
        if (snapshot.filter != _currentFilter.value || snapshot.searchActive != isDashboardSearchActive()) return
        requestDashboardScroll(
            reason = scrollReason,
            action = DashboardScrollAction.TOP,
            requiredUserScrollVersion = snapshot.userScrollVersion,
        )
    }

    suspend fun refreshLibraryCharacterCountIfDue() {
        try {
            repository.refreshLibraryCharacterCountIfDue()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            KardLeafLog.e("KardLeafHeatmapStats", "library character count refresh failed", error)
        }
    }

    private fun Note.looksLikeDashboardPreview(): Boolean =
        content.length >= DASHBOARD_NOTE_PREVIEW_LIMIT && content == contentPreview

    private fun Note.hasFullEditorContent(): Boolean =
        content.isNotEmpty() && !looksLikeDashboardPreview()

    private fun Note.looksLikeEmptyPlaceholder(reference: Note?): Boolean =
        content.isEmpty() &&
            contentPreview.isEmpty() &&
            reference?.content?.isNotEmpty() == true

    private fun Note.traceSummary(): String =
        "path=${file.path} titleLen=${title.length} contentLen=${content.length} previewLen=${contentPreview.length} " +
            "hasFull=${hasFullEditorContent()} dashboardPreview=${looksLikeDashboardPreview()}"

    private fun shortCallStack(): String = Throwable().stackTrace
        .drop(2)
        .take(8)
        .joinToString(" <- ") { frame -> "${frame.className.substringAfterLast('.')}.${frame.methodName}:${frame.lineNumber}" }

    private fun markOpenNoteShown(note: Note) {
        lastOpenNoteShownAtMs = SystemClock.elapsedRealtime()
        lastOpenNoteShownPath = note.file.path
    }

    fun setRootFolder(
        uri: Uri,
        scanImmediately: Boolean = true,
        scanWhenDatabaseEmpty: Boolean = true,
        onRootFolderReady: (() -> Unit)? = null,
    ) {
        val startMs = SystemClock.elapsedRealtime()
        logStartupPerf("setRootFolder start scanImmediately=$scanImmediately loadingBefore=${_isLoading.value}")
        if (scanImmediately) {
            externalRefreshJob?.cancel()
            _isImportingLibrary.value = true
        }
        _isLoading.value = scanImmediately
        _isPermissionNeeded.value = false
        viewModelScope.launch {
            var rootFolderReady = false
            try {
                kotlinx.coroutines.yield()
                logStartupPerf("setRootFolder repository start elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                rootFolderReady = repository.setRootFolder(
                    uriString = uri.toString(),
                    scanImmediately = scanImmediately,
                    scanWhenDatabaseEmpty = scanWhenDatabaseEmpty,
                )
                if (!rootFolderReady) {
                    _isPermissionNeeded.value = true
                    return@launch
                }
                if (scanImmediately) {
                    repository.isIndexing.first { isIndexing -> !isIndexing }
                    logStartupPerf("setRootFolder indexing done elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                }
                logStartupPerf("setRootFolder repository done elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                cleanupExpiredTrashIfNeeded()
                logStartupPerf("setRootFolder cleanup done elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
            } catch (e: Exception) {
                KardLeafLog.e("MainViewModel", "Failed to set root folder", e)
                _isPermissionNeeded.value = true
            } finally {
                _isLoading.value = false
                if (scanImmediately) {
                    _isImportingLibrary.value = false
                }
                if (rootFolderReady) {
                    onRootFolderReady?.invoke()
                }
                logStartupPerf("setRootFolder done elapsed=${SystemClock.elapsedRealtime() - startMs}ms loading=false")
            }
        }
    }

    fun refreshNotes(
        showVaultSwitchProgress: Boolean = false,
        reason: NoteRefreshReason = NoteRefreshReason.LOCAL,
        forceTop: Boolean = false,
        syncController: com.kangle.kardleaf.data.sync.SyncController? = null,
        onFailed: (String) -> Unit = {},
    ): Job {
        val startMs = SystemClock.elapsedRealtime()
        val viewportSnapshot = captureDashboardViewport()
        logStartupPerf("refreshNotes start reason=$reason loadingBefore=${_isLoading.value}")
        if (showVaultSwitchProgress) {
            _isVaultSwitchRefreshing.value = true
        }
        return viewModelScope.launch {
            _isLoading.value = true
            try {
                kotlinx.coroutines.yield()
                logStartupPerf("refreshNotes repository start elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                // Inactive libraries leave a durable refresh marker, even for same-size replacements.
                val pending = prefsManager.getRootUri()?.let { syncController?.retryPendingRefresh(it, restoreViewport = false) }
                val result = pending ?: if (reason == NoteRefreshReason.USER_PULL_REFRESH) {
                    repository.refreshNotesForUser()
                } else repository.refreshNotes()
                if (!result.success) onFailed("刷新未完成，请检查笔记库权限或稍后重试")
                if (showVaultSwitchProgress) {
                    repository.isIndexing.first { isIndexing -> !isIndexing }
                }
                applyRefreshViewportPolicy(reason, viewportSnapshot, result, forceTop = forceTop)
                logStartupPerf("refreshNotes repository done elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                cleanupExpiredTrashIfNeeded()
                if (result.success && (reason == NoteRefreshReason.COLD_START_REFRESH || reason == NoteRefreshReason.VAULT_SWITCH_REFRESH)) {
                    val batch = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        prefsManager.getRootUri()?.let(prefsManager::markorBatch)
                    }
                    if (batch != null && markorProgress.value == null) {
                        repository.isIndexing.first { !it }
                        interruptedMarkor.value = batch
                    }
                }
                logStartupPerf("refreshNotes cleanup done elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KardLeafLog.e("MainViewModel", "Failed to refresh notes", e)
                onFailed(com.kangle.kardleaf.data.sync.syncError(e))
            } finally {
                _isLoading.value = false
                if (showVaultSwitchProgress) {
                    _isVaultSwitchRefreshing.value = false
                }
                logStartupPerf("refreshNotes done elapsed=${SystemClock.elapsedRealtime() - startMs}ms loading=false")
            }
        }
    }

    fun onExternalVaultChanged(
        forceContentReloadFallback: Boolean = true,
        changedUri: Uri? = null,
        changedPaths: List<String> = emptyList(),
        reason: NoteRefreshReason = NoteRefreshReason.EXTERNAL_OBSERVER,
    ) {
        if (com.kangle.kardleaf.data.sync.SyncGate.activeRoot == prefsManager.getRootUri()) return
        if (prefsManager.getRootUri()?.let { prefsManager.syncPreferences.needsRefresh(it) } == true) return
        if (_isImportingLibrary.value) {
            logStartupPerf("externalVaultChanged skip library import")
            return
        }
        val startMs = SystemClock.elapsedRealtime()
        val viewportSnapshot = captureDashboardViewport()
        logStartupPerf(
            "externalVaultChanged scheduled forceFallback=$forceContentReloadFallback changedUri=${changedUri != null} " +
                "changedPaths=${changedPaths.size} editorOpen=${_isEditorOpen.value}",
        )
        externalRefreshJob?.cancel()
        externalRefreshJob =
            viewModelScope.launch {
                try {
                    logStartupPerf("externalVaultChanged run elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                    val openNotePath = _currentNote.value?.file?.path

                    val quickNotes = when {
                        changedUri != null -> listOfNotNull(repository.refreshSingleNoteByUri(changedUri))
                        changedPaths.isNotEmpty() -> changedPaths.mapNotNull { path ->
                            repository.refreshSingleNoteByPath(path)
                        }
                        openNotePath != null -> listOfNotNull(repository.refreshSingleNoteByPath(openNotePath))
                        else -> emptyList()
                    }
                    val quickOpenNote = quickNotes.firstOrNull { note -> note.file.path == openNotePath }

                    // 冲突检测：编辑器打开且有未保存修改，外部又改了同一文件且内容不同，
                    // 暂存外部版本交由用户选择，不静默覆盖编辑器内容
                    val conflictDetected =
                        _isEditorOpen.value &&
                            _editorDirty.value &&
                            quickOpenNote != null &&
                            quickOpenNote.content != _currentNote.value?.content

                    val refreshResult: RefreshResult
                    if (conflictDetected) {
                        _externalConflict.value = quickOpenNote
                        logStartupPerf("externalVaultChanged conflict refresh start elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                        refreshResult = repository.refreshNotes()
                    } else {
                        if (quickOpenNote != null && _currentNote.value?.file?.path == quickOpenNote.file.path) {
                            _currentNote.value = quickOpenNote
                        }

                        val shouldForceFullRefresh =
                            forceContentReloadFallback && quickNotes.isEmpty() && changedPaths.isEmpty()
                        refreshResult = when {
                            shouldForceFullRefresh -> {
                                logStartupPerf("externalVaultChanged fullRefresh start elapsed=${SystemClock.elapsedRealtime() - startMs}ms")
                                repository.refreshNotesFromExternalChange()
                            }
                            else -> {
                                logStartupPerf(
                                    "externalVaultChanged reconcile start paths=${changedPaths.size} " +
                                        "quickNotes=${quickNotes.size} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
                                )
                                repository.refreshNotes()
                            }
                        }

                        if (_isEditorOpen.value && openNotePath != null && _currentNote.value?.file?.path == openNotePath) {
                            val latest = repository.getNoteForEditor(openNotePath)
                            latest?.let { latestNote ->
                                if (_currentNote.value?.file?.path == openNotePath) {
                                    _currentNote.value = latestNote
                                }
                            }
                        }
                    }

                    applyRefreshViewportPolicy(
                        reason = reason,
                        snapshot = viewportSnapshot,
                        result = refreshResult,
                        changedOutsideScan = quickNotes.isNotEmpty(),
                    )
                    logStartupPerf("externalVaultChanged done elapsed=${SystemClock.elapsedRealtime() - startMs}ms conflict=$conflictDetected")
                } catch (e: Exception) {
                    KardLeafLog.e("MainViewModel", "Failed to refresh notes after external change", e)
                }
            }
    }

    fun resetPermissionNeeded() {
        _isPermissionNeeded.value = true
        _isLoading.value = false
    }

    internal val markorRequest = MutableStateFlow<MarkorRequest?>(null)
    internal val interruptedMarkor = MutableStateFlow<MarkorBatch?>(null)
    internal val markorProgress = MutableStateFlow<MarkorProgress?>(null)
    internal val markorNotice = MutableStateFlow<String?>(null)
    internal val markorResult = MutableStateFlow<String?>(null)

    internal fun runAutomaticEncryption(path: String) {
        if (markorProgress.value != null || path !in repository.automaticEncryption.value) return
        repository.automaticEncryption.update { it - path }
        if (repository.markorPasswords.isEmpty()) {
            repository.automaticEncryption.value = emptySet()
            markorResult.value = "加密分类中有未加密的笔记，请添加默认加密密码后刷新笔记库。"
            return
        }
        runMarkor(MarkorRequest(path, MarkorAction.Encrypt, folder = true), "", remember = false)
    }

    internal fun resumeMarkor(batch: MarkorBatch) {
        if (!interruptedMarkor.compareAndSet(batch, null) || batch.root != prefsManager.getRootUri()) return
        val action = if (batch.encrypt) MarkorAction.Encrypt else MarkorAction.Decrypt
        val request = MarkorRequest(batch.folder, action, folder = true, resume = batch)
        if (if (batch.encrypt) repository.markorPasswords.isEmpty() else !repository.hasMarkorPassword) {
            markorRequest.value = request
        } else {
            runMarkor(request, "", remember = false)
        }
    }

    internal fun manageMarkorPasswords() {
        markorRequest.value = MarkorRequest("", MarkorAction.Password)
    }

    internal fun dismissMarkor() {
        markorRequest.value?.resume?.let { prefsManager.clearMarkorBatch(it.root) }
        markorRequest.value = null
    }

    internal fun runMarkor(request: MarkorRequest, password: String, remember: Boolean) {
        if (markorProgress.value != null) return
        val action = request.action
        val batch = request.folder
        val label = (if (request.resume == null) "正在" else "继续") + action.label
        markorNotice.value = null
        markorProgress.value = if (batch) MarkorProgress("$label…", request.path) else MarkorProgress("正在处理…")
        markorRequest.value = null
        viewModelScope.launch {
            try {
                if (password.isNotEmpty()) {
                    if (action == MarkorAction.Password) {
                        repository.unlockMarkor(request.path, password, remember)
                    } else if (action != MarkorAction.Decrypt) {
                        repository.setMarkorPasswords(repository.markorPasswords + password, refreshIndex = false)
                    }
                }
                when (action) {
                    MarkorAction.Password -> if (repository.canRead(request.path)) openNoteByPath(request.path)
                    MarkorAction.Encrypt, MarkorAction.Decrypt -> {
                        val result = repository.convertMarkor(
                            request.path, request.folder, action == MarkorAction.Encrypt, password, remember, request.resume,
                        ) { done, total ->
                            markorProgress.value = MarkorProgress("$label · $done / $total 篇", request.path.takeIf { batch })
                        }
                        if (!batch && result.success) _selectedNotes.update { it - request.path }
                        if (batch && result.success && action == MarkorAction.Decrypt) {
                            FolderLock.destination(request.path)?.let { folderLocks.onMoved(request.path, it) }
                        }
                        if (batch && result.success) markorNotice.value = action.label + "完成 · " + result.message
                        else markorResult.value = result.message
                    }
                }
            } catch (_: MarkorPasswordRequired) {
                if (batch || repository.canRead(request.path)) markorRequest.value = request.copy(retry = true)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                markorResult.value = if (batch && e !is IllegalStateException) {
                    "批量转换未完成，请检查文件和存储权限后刷新笔记库。"
                } else e.message ?: "处理失败，请检查文件和存储权限"
            } finally {
                markorProgress.value = null
            }
        }
    }

    fun openNoteByPath(notePath: String) {
        val normalizedPath = normalizeNotePath(notePath)
        if (normalizedPath.isBlank()) return
        if (!repository.canRead(normalizedPath)) {
            folderLocks.unlock { openNoteByPath(normalizedPath) }
            return
        }
        viewModelScope.launch {
            openResolvedNoteByPath(normalizedPath, "openNoteByPath")
        }
    }

    fun openWikilinkTarget(target: String, sourcePath: String = "") {
        val rawTarget = target.trim()
        if (rawTarget.isBlank()) return
        viewModelScope.launch {
            val resolution = runCatching {
                repository.resolveWikilinkTarget(rawTarget, sourcePath)
            }.getOrNull()
            KardLeafLog.d(
                "KardLeafWikiLinkTrace",
                "click rawLink=$rawTarget sourcePath=$sourcePath resolutionStatus=${resolution?.status ?: "ERROR"} " +
                    "targetPath=${resolution?.targetPath} targetRecordId=${resolution?.targetRecordId}",
            )
            when {
                resolution?.status == com.kangle.kardleaf.data.database.NoteLinkResolutionStatus.RESOLVED &&
                    !resolution.targetPath.isNullOrBlank() -> openResolvedNoteByPath(resolution.targetPath, "wikilink")
                resolution?.status == com.kangle.kardleaf.data.database.NoteLinkResolutionStatus.AMBIGUOUS -> {
                    KardLeafLog.w("KardLeafWikiLinkTrace", "ambiguous target=$rawTarget candidates=${resolution.candidates.size}")
                    _wikilinkPrompt.value = WikilinkPrompt.Ambiguous(rawTarget, sourcePath, resolution.candidateDetails)
                }
                else -> {
                    KardLeafLog.w("KardLeafWikiLinkTrace", "unresolved target=$rawTarget")
                    _wikilinkPrompt.value = WikilinkPrompt.Unresolved(rawTarget, sourcePath)
                }
            }
        }
    }

    fun dismissWikilinkPrompt() {
        _wikilinkPrompt.value = null
    }

    fun openWikilinkCandidate(path: String) {
        _wikilinkPrompt.value = null
        openNoteByPath(path)
    }

    fun createWikilinkNote(target: String, sourcePath: String = "") {
        val raw = target.substringBefore('|').substringBefore('#').trim()
        val normalized = raw.replace("\\", "/").trim('/')
        if (normalized.isBlank()) {
            dismissWikilinkPrompt()
            return
        }
        val withoutExtension = if (normalized.endsWith(".md", ignoreCase = true)) normalized.dropLast(3) else normalized
        val parts = withoutExtension.split('/').map { it.trim() }.filter { it.isNotBlank() && it != "." && it != ".." }
        val title = com.kangle.kardleaf.data.utils.NoteFormatUtils.sanitizeMarkdownFileBaseName(parts.lastOrNull().orEmpty())
        if (title.isBlank()) {
            dismissWikilinkPrompt()
            return
        }
        val sourceFolder = sourcePath.replace("\\", "/").substringBeforeLast('/', "")
        val folder = if (parts.size > 1) parts.dropLast(1).joinToString("/") else sourceFolder
        viewModelScope.launch {
            val existing = repository.resolveWikilinkTarget(raw, sourcePath)
            if (existing.status != com.kangle.kardleaf.data.database.NoteLinkResolutionStatus.UNRESOLVED) {
                dismissWikilinkPrompt()
                openWikilinkTarget(raw, sourcePath)
                return@launch
            }
            val draft = Note(
                file = java.io.File(folder, "$title.md"),
                title = title,
                content = "",
                lastModified = java.util.Date(),
                createdAt = java.util.Date(),
                color = 0xFFFFFFFF,
                reminder = null,
                isPinned = false,
                isFavorite = false,
                isArchived = false,
                isTrashed = false,
            )
            val savedPath = repository.saveNote(draft, oldFile = null, saveHistory = false)
            dismissWikilinkPrompt()
            if (savedPath.isBlank()) {
                KardLeafLog.w("KardLeafWikiLinkTrace", "create unresolved failed target=$raw folder=$folder")
                return@launch
            }
            repository.refreshNotes()
            openResolvedNoteByPath(savedPath, "wikilink-create")
        }
    }

    fun outgoingWikilinks(notePath: String): Flow<List<NoteLinkEntity>> =
        if (notePath.isBlank()) flowOf(emptyList()) else repository.getOutgoingWikilinks(notePath)

    fun backlinks(notePath: String): Flow<List<NoteLinkEntity>> =
        if (notePath.isBlank()) flowOf(emptyList()) else repository.getBacklinks(notePath)

    fun openRecordNote(recordKey: String) {
        val key = recordKey.trim()
        if (key.isBlank()) return
        viewModelScope.launch {
            val resolvedPath = runCatching {
                repository.resolveRecordNotePath(key)
            }.getOrNull()
            if (resolvedPath.isNullOrBlank()) {
                KardLeafLog.w(EDITOR_TRACE_TAG, "openRecordNote no note key=$key")
                return@launch
            }
            openResolvedNoteByPath(normalizeNotePath(resolvedPath), "openRecordNote")
        }
    }

    private suspend fun openResolvedNoteByPath(
        normalizedPath: String,
        source: String,
    ) {
        val startMs = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "vm openResolvedNoteByPath start source=$source path=$normalizedPath",
        )
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "openResolved start source=$source path=$normalizedPath currentFilter=${_currentFilter.value} " +
                "visibleNotes=${notes.value.size} uiItems=${uiItems.value.size} thread=${Thread.currentThread().name}",
        )
        val note = runCatching {
            repository.getCachedNote(normalizedPath) ?: repository.getNoteForEditor(normalizedPath)
        }.getOrNull()
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "vm openResolvedNoteByPath resolved source=$source path=$normalizedPath elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                "noteContentLen=${note?.content?.length ?: -1} notePreviewLen=${note?.contentPreview?.length ?: -1}",
        )
        if (note != null) {
            openNote(note)
        } else {
            KardLeafLog.w(EDITOR_TRACE_TAG, "$source no note path=$normalizedPath")
        }
    }

    fun openNoteAtSearchMatch(
        note: Note,
        query: String,
        openSession: EditorOpenSession? = null,
        renderedMatch: SearchMatch? = null,
    ) {
        val dashboardMatchState = dashboardSearchMatches.value
            .takeIf { it.query == query }
        val dashboardMatch = renderedMatch ?: dashboardMatchState?.matchesByNoteId?.get(note.id)
        val options = dashboardMatch?.options ?: dashboardMatchState?.options ?: _searchOptions.value
        // SQLite offsets count code points; resolve the first match again against full UTF-16 text.
        val preferredStart = if (options == NoteSearchOptions()) -1 else dashboardMatch?.startOffset ?: -1
        KardLeafLog.d(
            SEARCH_TRACE_TAG,
            "dashboard jump request ${SearchQueryUtils.describeForLog(query)} " +
                "options=${dashboardMatchState?.options ?: _searchOptions.value} scope=${dashboardMatch?.scope ?: "none"} " +
                "preferredStart=$preferredStart",
        )
        prepareEditorSearchJump(note, dashboardMatch?.query ?: query, preferredStart, options, dashboardMatch?.scope)
        openNote(note, openSession)
    }

    fun prepareEditorSearchJump(
        note: Note,
        query: String,
        preferredStart: Int = -1,
        options: NoteSearchOptions = NoteSearchOptions(),
        scope: String? = null,
    ) {
        if (query.isNotEmpty()) {
            editorSearchJumpRequestId += 1
            _pendingEditorSearchJump.value = EditorSearchJump(
                requestId = editorSearchJumpRequestId,
                noteId = note.id,
                query = query,
                preferredStart = preferredStart,
                options = options,
                scope = scope,
            )
            KardLeafLog.d(
                SEARCH_TRACE_TAG,
                "dashboard jump queued ${SearchQueryUtils.describeForLog(query)} " +
                    "preferredStart=$preferredStart requestId=$editorSearchJumpRequestId",
            )
        }
    }

    fun consumeEditorSearchJump(requestId: Long) {
        if (_pendingEditorSearchJump.value?.requestId == requestId) {
            _pendingEditorSearchJump.value = null
        }
    }

    fun openNoteForEditing(note: Note) {
        _pendingEditorEditNoteId.value = note.id
        openNote(note)
    }

    fun consumeEditorEditRequest(noteId: String) {
        if (_pendingEditorEditNoteId.value == noteId) {
            _pendingEditorEditNoteId.value = null
        }
    }

    fun openNote(
        note: Note,
        openSession: EditorOpenSession? = null,
    ) {
        if (!repository.canRead(note.id)) {
            folderLocks.unlock { openNoteByPath(note.id) }
            return
        }
        if (!note.id.isJenc() && FolderLock.encrypted(note.folder)) {
            markorResult.value = "此笔记尚未加密，请检查默认加密密码并刷新笔记库后再打开。"
            return
        }
        val converting = markorProgress.value?.folder
        if (converting != null && note.id.startsWith("$converting/")) return
        if (note.file.name.isJenc() && !repository.hasMarkorPassword) {
            markorRequest.value = MarkorRequest(note.id, MarkorAction.Password)
            return
        }
        val requestVersion = ++openNoteRequestVersion
        val notePath = note.file.path
        // Only a reopen of this note needs the final path and content of its in-flight save.
        val root = prefsManager.getRootUri()
        pendingExitSaves[root to notePath]?.let { pending ->
            viewModelScope.launch {
                val saved = pending.await() ?: return@launch
                if (requestVersion == openNoteRequestVersion && root == prefsManager.getRootUri()) {
                    openNote(saved, openSession)
                }
            }
            return
        }
        val startMs = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            EDITOR_TRACE_TAG,
            "openNote start request=$requestVersion editorOpen=${_isEditorOpen.value} source=${note.traceSummary()}",
        )
        KardLeafLog.d(
            LARGE_NOTE_OPEN_TRACE_TAG,
            "vm openNote start request=$requestVersion path=$notePath editorOpen=${_isEditorOpen.value} " +
                "sourceContentLen=${note.content.length} sourcePreviewLen=${note.contentPreview.length} isOpening=${_isOpeningNoteContent.value} " +
                (openSession?.trace() ?: "sessionId=-1"),
        )
        val currentFilterValueForOpen = _currentFilter.value
        val visibleNotesForOpen = notes.value
        val visibleUiItemsForOpen = uiItems.value
        val normalizedNoteFolderForOpen = normalizeFolderPath(note.folder)
        val normalizedNoteParentForOpen = normalizeFolderPath(notePath.substringBeforeLast("/", missingDelimiterValue = ""))
        val visibleSameFolderCountForOpen = visibleNotesForOpen.count {
            normalizeFolderPath(it.folder) == normalizedNoteFolderForOpen
        }
        val visibleSameParentPathCountForOpen = visibleNotesForOpen.count {
            normalizeFolderPath(it.file.path.substringBeforeLast("/", missingDelimiterValue = "")) == normalizedNoteParentForOpen
        }
        KardLeafLog.d(
            OPEN_PATH_PROBE_TAG,
            "openTap vm request=$requestVersion path=$notePath folder=${note.folder} parent=$normalizedNoteParentForOpen " +
                "currentFilter=$currentFilterValueForOpen visibleNotes=${visibleNotesForOpen.size} visibleUiItems=${visibleUiItemsForOpen.size} " +
                "visibleSameFolder=$visibleSameFolderCountForOpen visibleSameParentPath=$visibleSameParentPathCountForOpen " +
                "sourceContentLen=${note.content.length} sourcePreviewLen=${note.contentPreview.length} " +
                "editorOpen=${_isEditorOpen.value} opening=${_isOpeningNoteContent.value} thread=${Thread.currentThread().name}",
        )
        _externalNoteDraft.value = null
        _editorDirty.value = false
        _externalConflict.value = null
        _isShowingPartialLargeNote.value = false
        pendingLargeFullNote = null

        viewModelScope.launch {
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "vm openNote coroutine start request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms path=$notePath",
            )
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "openCoroutine start request=$requestVersion path=$notePath elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "currentFilter=${_currentFilter.value} visibleNotes=${notes.value.size} uiItems=${uiItems.value.size} " +
                    "thread=${Thread.currentThread().name}",
            )
            // Initialize from a full editor row when it is already available.
            // Otherwise open a lightweight loading shell, never the dashboard preview text.
            val cachedNote =
                try {
                    repository.getCachedNote(notePath)
                } catch (e: Exception) {
                    KardLeafLog.e(EDITOR_TRACE_TAG, "openNote cached load failed request=$requestVersion path=$notePath", e)
                    null
                }
            KardLeafLog.d(
                EDITOR_TRACE_TAG,
                "openNote cached loaded request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "cached=${cachedNote?.traceSummary() ?: "null"}",
            )
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "vm cached loaded request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "cachedContentLen=${cachedNote?.content?.length ?: -1} cachedPreviewLen=${cachedNote?.contentPreview?.length ?: -1} " +
                    "hasFull=${cachedNote?.hasFullEditorContent()}",
            )

            if (requestVersion != openNoteRequestVersion) {
                KardLeafLog.d(EDITOR_TRACE_TAG, "openNote cached result ignored stale request=$requestVersion latest=$openNoteRequestVersion path=$notePath")
                return@launch
            }

            // A short dashboard excerpt can be the complete text of the *previous* version.
            val waitForFile = notePath.isJenc() || repository.pendingSyncRefresh()
            val initialNote = when {
                waitForFile -> null
                cachedNote?.hasFullEditorContent() == true -> cachedNote
                note.hasFullEditorContent() -> note
                else -> null
            }
            val openingCacheNote = when {
                waitForFile || initialNote != null -> null
                cachedNote?.content?.isNotEmpty() == true -> cachedNote
                note.content.isNotEmpty() -> note
                else -> null
            }

            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "vm open decision request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms path=$notePath " +
                    "cachedContentLen=${cachedNote?.content?.length ?: -1} cachedPreviewLen=${cachedNote?.contentPreview?.length ?: -1} " +
                    "cachedHasFull=${cachedNote?.hasFullEditorContent()} cachedDashboardPreview=${cachedNote?.looksLikeDashboardPreview()} " +
                    "sourceContentLen=${note.content.length} sourcePreviewLen=${note.contentPreview.length} " +
                    "sourceHasFull=${note.hasFullEditorContent()} sourceDashboardPreview=${note.looksLikeDashboardPreview()} " +
                    "initialContentLen=${initialNote?.content?.length ?: -1} openingCacheContentLen=${openingCacheNote?.content?.length ?: -1} " +
                    "willSetOpening=${initialNote == null}",
            )

            if (initialNote != null) {
                KardLeafLog.d(
                    EDITOR_TRACE_TAG,
                    "openNote show initial request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "initial=${initialNote.traceSummary()}",
                )
                KardLeafLog.d(
                    LARGE_NOTE_OPEN_TRACE_TAG,
                    "vm set opening initial request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "path=$notePath previousOpening=${_isOpeningNoteContent.value} nextOpening=false " +
                        "contentLen=${initialNote.content.length}",
                )
                _isOpeningNoteContent.value = false
                _isShowingPartialLargeNote.value = false
                _currentNote.value = initialNote
                _isEditorOpen.value = true
                KardLeafLog.d(
                    LARGE_NOTE_OPEN_TRACE_TAG,
                    "vm show initial request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "contentLen=${initialNote.content.length} previewLen=${initialNote.contentPreview.length} " +
                        "isOpening=${_isOpeningNoteContent.value} editorOpen=${_isEditorOpen.value}",
                )
                markOpenNoteShown(initialNote)
            } else if (openingCacheNote != null) {
                KardLeafLog.d(
                    EDITOR_TRACE_TAG,
                    "openNote show opening cache request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "cache=${openingCacheNote.traceSummary()}",
                )
                _isOpeningNoteContent.value = true
                _currentNote.value = openingCacheNote
                _isEditorOpen.value = true
                KardLeafLog.d(
                    LARGE_NOTE_OPEN_TRACE_TAG,
                    "vm show opening cache request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "contentLen=${openingCacheNote.content.length} previewLen=${openingCacheNote.contentPreview.length} " +
                        "isOpening=${_isOpeningNoteContent.value} editorOpen=${_isEditorOpen.value}",
                )
                markOpenNoteShown(openingCacheNote)
            } else {
                val shellNote = note.copy(content = "", contentPreview = "")
                KardLeafLog.w(
                    EDITOR_TRACE_TAG,
                    "openNote show loading shell request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "sourceContentLen=${note.content.length} sourcePreviewLen=${note.contentPreview.length}",
                )
                _isOpeningNoteContent.value = true
                _currentNote.value = shellNote
                _isEditorOpen.value = true
                KardLeafLog.d(
                    LARGE_NOTE_OPEN_TRACE_TAG,
                    "vm show loading shell request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "path=$notePath isOpening=${_isOpeningNoteContent.value} editorOpen=${_isEditorOpen.value}",
                )
                markOpenNoteShown(shellNote)
            }

            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "vm full load start request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms path=$notePath",
            )
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "fullLoad start request=$requestVersion path=$notePath elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "currentFilter=${_currentFilter.value} visibleNotes=${notes.value.size} uiItems=${uiItems.value.size} " +
                    "thread=${Thread.currentThread().name}",
            )
            var openError: Exception? = null
            val fullNote =
                try {
                    repository.getNoteForEditor(notePath, openSession, reportFailure = true)
                } catch (e: Exception) {
                    openError = e
                    KardLeafLog.e(EDITOR_TRACE_TAG, "openNote full load failed request=$requestVersion path=$notePath", e)
                    null
                }
            KardLeafLog.d(
                EDITOR_TRACE_TAG,
                "openNote full loaded request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "full=${fullNote?.traceSummary() ?: "null"}",
            )
            KardLeafLog.d(
                LARGE_NOTE_OPEN_TRACE_TAG,
                "vm full loaded request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "fullContentLen=${fullNote?.content?.length ?: -1} fullPreviewLen=${fullNote?.contentPreview?.length ?: -1} " +
                    "isOpening=${_isOpeningNoteContent.value} " +
                    (openSession?.trace(fullNote?.content?.length) ?: "sessionId=-1"),
            )
            KardLeafLog.d(
                OPEN_PATH_PROBE_TAG,
                "fullLoad done request=$requestVersion path=$notePath elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                    "ok=${fullNote != null} fullContentLen=${fullNote?.content?.length ?: -1} fullFolder=${fullNote?.folder} " +
                    "opening=${_isOpeningNoteContent.value} editorOpen=${_isEditorOpen.value} thread=${Thread.currentThread().name}",
            )

            if (requestVersion != openNoteRequestVersion) {
                KardLeafLog.d(EDITOR_TRACE_TAG, "openNote full result ignored stale request=$requestVersion latest=$openNoteRequestVersion path=$notePath")
                return@launch
            }

            if (fullNote != null) {
                val current = _currentNote.value
                val isSameOpenedNote = _isEditorOpen.value && current?.file?.path == notePath
                val hasNotOpenedYet = !_isEditorOpen.value || current == null
                val currentContentEmpty = current?.content.isNullOrEmpty()
                val fullNoteIsSuspiciousBlank = !waitForFile && (
                    fullNote.looksLikeEmptyPlaceholder(current) ||
                        (fullNote.content.isEmpty() && fullNote.contentPreview.isEmpty() && note.contentPreview.isNotEmpty())
                    )

                KardLeafLog.d(
                    LARGE_NOTE_OPEN_TRACE_TAG,
                    "vm clear opening before full decision request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                        "path=$notePath previousOpening=${_isOpeningNoteContent.value} fullLen=${fullNote.content.length} editorOpen=${_isEditorOpen.value}",
                )
                _isOpeningNoteContent.value = false
                val editorKernelForOpen = prefsManager.getEditorKernel()
                val shouldUseCodeMirrorEditor =
                    editorKernelForOpen == PrefsManager.EditorKernel.CODEMIRROR_LIVE_PREVIEW
                val isSameContentAlreadyShown =
                    isSameOpenedNote &&
                        current != null &&
                        current.title == fullNote.title &&
                        current.content == fullNote.content &&
                        current.contentPreview == fullNote.contentPreview &&
                        current.noteType == fullNote.noteType
                if (isSameContentAlreadyShown) {
                    pendingLargeFullNote = null
                    KardLeafLog.d(
                        EDITOR_TRACE_TAG,
                        "openNote skip same full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "same=$isSameOpenedNote contentLen=${fullNote.content.length}",
                    )
                    KardLeafLog.d(
                        LARGE_NOTE_OPEN_TRACE_TAG,
                        "vm skip same full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "contentLen=${fullNote.content.length} isOpening=${_isOpeningNoteContent.value} editorOpen=${_isEditorOpen.value}",
                    )
                } else if (!fullNoteIsSuspiciousBlank &&
                    (hasNotOpenedYet || (isSameOpenedNote && (shouldUseCodeMirrorEditor || !_editorDirty.value || currentContentEmpty)))
                ) {
                    KardLeafLog.d(
                        EDITOR_TRACE_TAG,
                        "openNote show full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "hasNotOpenedYet=$hasNotOpenedYet same=$isSameOpenedNote dirty=${_editorDirty.value} " +
                            "currentEmpty=$currentContentEmpty codeMirror=$shouldUseCodeMirrorEditor kernel=$editorKernelForOpen",
                    )
                    _isShowingPartialLargeNote.value = false
                    pendingLargeFullNote = null
                    _currentNote.value = fullNote
                    _isEditorOpen.value = true
                    KardLeafLog.d(
                        LARGE_NOTE_OPEN_TRACE_TAG,
                        "vm show full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "contentLen=${fullNote.content.length} previewLen=${fullNote.contentPreview.length} isOpening=${_isOpeningNoteContent.value} " +
                            "editorOpen=${_isEditorOpen.value} codeMirror=$shouldUseCodeMirrorEditor kernel=$editorKernelForOpen",
                    )
                    markOpenNoteShown(fullNote)
                } else {
                    KardLeafLog.w(
                        EDITOR_TRACE_TAG,
                        "openNote skip full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "suspiciousBlank=$fullNoteIsSuspiciousBlank hasNotOpenedYet=$hasNotOpenedYet same=$isSameOpenedNote " +
                            "dirty=${_editorDirty.value} currentEmpty=$currentContentEmpty",
                    )
                    KardLeafLog.w(
                        LARGE_NOTE_OPEN_TRACE_TAG,
                        "vm skip full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms " +
                            "suspiciousBlank=$fullNoteIsSuspiciousBlank hasNotOpenedYet=$hasNotOpenedYet same=$isSameOpenedNote " +
                            "dirty=${_editorDirty.value} currentEmpty=$currentContentEmpty currentContentLen=${current?.content?.length ?: -1} " +
                            "fullContentLen=${fullNote.content.length} isOpening=${_isOpeningNoteContent.value}",
                    )
                }
            } else {
                val current = _currentNote.value
                val shouldClearMissingOpen = current?.file?.path == notePath && !_editorDirty.value
                _isOpeningNoteContent.value = false
                _isShowingPartialLargeNote.value = false
                pendingLargeFullNote = null
                if (shouldClearMissingOpen) {
                    KardLeafLog.w(
                        EDITOR_TRACE_TAG,
                        "openNote close missing full request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms path=$notePath",
                    )
                    _currentNote.value = null
                    _isEditorOpen.value = false
                }
            }

            if (fullNote == null && notePath.isJenc()) {
                markorOpenFailure(notePath, openError)
                return@launch
            }
            if (fullNote == null && !_isEditorOpen.value) {
                // Do not open the editor with the dashboard preview or an empty placeholder.
                // Keeping the dashboard visible is better than entering a permanently blank note.
                val emptyCachedNote = cachedNote?.takeIf { it.content.isEmpty() && it.contentPreview.isEmpty() }
                if (emptyCachedNote != null && note.contentPreview.isEmpty()) {
                    KardLeafLog.w(
                        EDITOR_TRACE_TAG,
                        "openNote show empty cached request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms path=$notePath",
                    )
                    _currentNote.value = emptyCachedNote
                    _isEditorOpen.value = true
                    markOpenNoteShown(emptyCachedNote)
                } else {
                    KardLeafLog.e(
                        EDITOR_TRACE_TAG,
                        "openNote failed no editor opened request=$requestVersion elapsed=${SystemClock.elapsedRealtime() - startMs}ms path=$notePath",
                    )
                }
            }
        }
    }

    private fun markorOpenFailure(path: String, error: Exception?) {
        when (error) {
            is MarkorPasswordRequired -> markorRequest.value = MarkorRequest(path, MarkorAction.Password, retry = true)
            is java.nio.charset.CharacterCodingException -> markorResult.value = "文件内容损坏或不是 UTF-8 文本"
            is IllegalArgumentException, is IllegalStateException -> markorResult.value = error.message ?: "加密文件格式错误"
            else -> markorResult.value = "无法读取加密文件，请检查文件及存储权限"
        }
    }

    fun promotePartialLargeNoteForEditing() {
        val current = _currentNote.value
        if (!_isShowingPartialLargeNote.value || current == null) {
            KardLeafLog.d(EDITOR_TRACE_TAG, "promote partial large ignored partial=${_isShowingPartialLargeNote.value} current=${current?.traceSummary()}")
            return
        }
        if (_editorDirty.value) {
            KardLeafLog.w(EDITOR_TRACE_TAG, "promote partial large blocked dirty current=${current.traceSummary()}")
            return
        }
        val currentPath = current.file.path
        val cachedFull = pendingLargeFullNote?.takeIf { it.file.path == currentPath }
        if (cachedFull != null) {
            KardLeafLog.d(
                EDITOR_TRACE_TAG,
                "promote partial large using cached full path=$currentPath cacheLen=${current.content.length} fullLen=${cachedFull.content.length}",
            )
            _isOpeningNoteContent.value = false
            _isShowingPartialLargeNote.value = false
            pendingLargeFullNote = null
            _currentNote.value = cachedFull
            _isEditorOpen.value = true
            markOpenNoteShown(cachedFull)
            return
        }

        val requestVersion = openNoteRequestVersion
        KardLeafLog.d(
            EDITOR_TRACE_TAG,
            "promote partial large load full start request=$requestVersion path=$currentPath cacheLen=${current.content.length}",
        )
        _isOpeningNoteContent.value = true
        viewModelScope.launch {
            val startMs = SystemClock.elapsedRealtime()
            val fullNote = try {
                repository.getNoteForEditor(currentPath)
            } catch (e: Exception) {
                KardLeafLog.e(EDITOR_TRACE_TAG, "promote partial large load full failed path=$currentPath", e)
                null
            }
            if (requestVersion != openNoteRequestVersion || _currentNote.value?.file?.path != currentPath) {
                KardLeafLog.d(
                    EDITOR_TRACE_TAG,
                    "promote partial large ignored stale request=$requestVersion latest=$openNoteRequestVersion path=$currentPath",
                )
                return@launch
            }
            _isOpeningNoteContent.value = false
            if (fullNote == null) {
                KardLeafLog.w(EDITOR_TRACE_TAG, "promote partial large no full note path=$currentPath")
                return@launch
            }
            if (_editorDirty.value) {
                KardLeafLog.w(EDITOR_TRACE_TAG, "promote partial large skip full because dirty path=$currentPath")
                return@launch
            }
            KardLeafLog.d(
                EDITOR_TRACE_TAG,
                "promote partial large show full path=$currentPath fullLen=${fullNote.content.length} elapsed=${SystemClock.elapsedRealtime() - startMs}ms",
            )
            _isShowingPartialLargeNote.value = false
            pendingLargeFullNote = null
            _currentNote.value = fullNote
            _isEditorOpen.value = true
            markOpenNoteShown(fullNote)
        }
    }

    fun createNote(
        draft: KardLeafCustomFeatures.ExternalNoteDraft? = null,
        source: String = "unspecified",
    ) {
        if (!repository.canRead(draft?.folder.orEmpty())) {
            folderLocks.unlock { createNote(draft, source) }
            return
        }
        val destination = draft?.folder?.takeIf { it.isNotBlank() }
            ?: if (draft?.forceRootFolder == true) "" else (_currentFilter.value as? NoteFilter.Label)?.name.orEmpty()
        if (!repository.canRead(destination)) {
            folderLocks.notice = "请先点击锁定提示解锁分类"
            return
        }
        if (FolderLock.encrypted(destination) && repository.markorPasswords.isEmpty()) {
            markorResult.value = "在加密分类中新建笔记需要默认加密密码，请先添加密码后重试。"
            manageMarkorPasswords()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val current = _currentNote.value
        val ageSinceOpen = if (lastOpenNoteShownAtMs > 0L) now - lastOpenNoteShownAtMs else -1L
        val stack = shortCallStack()
        if (source == "unspecified") {
            KardLeafLog.w(
                EDITOR_TRACE_TAG,
                "createNote ignored source=unspecified current=${current?.traceSummary()} lastOpenPath=$lastOpenNoteShownPath ageSinceOpen=${ageSinceOpen}ms stack=$stack",
            )
            return
        }
        if (_isEditorOpen.value && current != null) {
            KardLeafLog.w(
                EDITOR_TRACE_TAG,
                "createNote ignored while real note is open source=$source current=${current.traceSummary()} lastOpenPath=$lastOpenNoteShownPath ageSinceOpen=${ageSinceOpen}ms stack=$stack",
            )
            return
        }
        KardLeafLog.d(
            EDITOR_TRACE_TAG,
            "createNote external allowed source=$source draftTitleLen=${draft?.title?.length ?: -1} draftContentLen=${draft?.content?.length ?: -1} " +
                "lastOpenPath=$lastOpenNoteShownPath ageSinceOpen=${ageSinceOpen}ms stack=$stack",
        )
        openNoteRequestVersion++
        _externalNoteDraft.value = draft ?: KardLeafCustomFeatures.ExternalNoteDraft()
        _currentNote.value = null
        _isOpeningNoteContent.value = false
        _isShowingPartialLargeNote.value = false
        pendingLargeFullNote = null
        _isEditorOpen.value = true
        _editorDirty.value = false
        _externalConflict.value = null
    }

    fun createQuickNote(source: String = "dashboard_quick_memo") {
        createNote(
            KardLeafCustomFeatures.ExternalNoteDraft(
                title = "",
                folder = PrefsManager.DEFAULT_QUICK_NOTE_FOLDER_NAME,
                isTemporary = false,
            ),
            source = source,
        )
    }

    fun beginEditorCloseAnimation() {
        if (!_isEditorOpen.value) return
        openNoteRequestVersion++
        _isOpeningNoteContent.value = false
        _isShowingPartialLargeNote.value = false
        pendingLargeFullNote = null
        _editorDirty.value = false
        _externalConflict.value = null
    }

    fun finishEditorCloseAnimation() {
        _isEditorOpen.value = false
        _currentNote.value = null
        _externalNoteDraft.value = null
        _isOpeningNoteContent.value = false
        _isShowingPartialLargeNote.value = false
        pendingLargeFullNote = null
        _editorDirty.value = false
        _externalConflict.value = null
    }

    fun closeEditor() {
        beginEditorCloseAnimation()
        finishEditorCloseAnimation()
    }

    /** 编辑器标记是否有未保存修改，用于外部文件变化时的冲突检测 */
    fun setEditorDirty(dirty: Boolean) {
        if (dirty) editorRevision++
        _editorDirty.value = dirty
    }

    /** 用户选择保留自己的修改：丢弃外部版本，继续编辑 */
    fun dismissExternalConflict() {
        _externalConflict.value = null
    }

    /** 用户选择使用外部版本：加载外部内容，清空脏标记与冲突 */
    fun applyExternalConflict() {
        val external = _externalConflict.value ?: return
        _currentNote.value = external
        _editorDirty.value = false
        _externalConflict.value = null
    }

    fun setFilter(filter: NoteFilter) {
        KardLeafLog.d(
            CUSTOM_SORT_FLASH_TAG,
            "setFilter from=${_currentFilter.value} to=$filter sortVersion=${_folderSortVersion.value}",
        )
        if (_currentFilter.value == filter) {
            return
        }
        invalidateDashboardScrollIntent()
        _customSortDragModeEnabled.value = false
        _currentFilter.value = filter
        persistLastFilter(filter)
    }

    fun revealNoteInParentFolder(note: Note) {
        val parentPath = dashboardParentFolderPath(note.file.path)
        val targetFilter = if (parentPath.isBlank()) NoteFilter.All else NoteFilter.Label(parentPath)
        KardLeafLog.d(
            KardLeafLogTags.DASHBOARD_SCROLL,
            "file tree reveal path=${note.file.path} parent=$parentPath filter=$targetFilter",
        )
        clearSearch()
        navigateTo(Screen.Dashboard)
        setFilter(targetFilter)
        requestDashboardScroll(
            reason = DashboardScrollReason.FILE_TREE_REVEAL,
            action = DashboardScrollAction.REVEAL_PATH,
            targetPath = note.file.path,
        )
    }

    fun setCustomSortDragModeEnabled(enabled: Boolean) {
        _customSortDragModeEnabled.value = enabled
    }

    /**
     * "显示当前标签全部笔记"：点击高亮的分类标签时 toggle 递归显示。
     * 进入递归模式后展示该文件夹及其所有子文件夹的笔记；再次点击高亮标签回到精确模式。
     * recursive 是临时浏览状态，不持久化，重启后回到精确模式。
     */
    fun showAllInFolder(path: String) {
        val current = _currentFilter.value
        val alreadyRecursive = current is NoteFilter.Label && current.recursive && current.name == path
        val newFilter = NoteFilter.Label(path, recursive = !alreadyRecursive)
        KardLeafLog.d(
            CUSTOM_SORT_FLASH_TAG,
            "showAllInFolder current=$current path=$path alreadyRecursive=$alreadyRecursive to=$newFilter",
        )
        invalidateDashboardScrollIntent()
        _customSortDragModeEnabled.value = false
        _currentFilter.value = newFilter
        // 持久化为普通 LABEL（不带 recursive），重启恢复精确模式
        persistLastFilter(NoteFilter.Label(path))
    }

    fun navigateUpFolder(): Boolean {
        val path = (_currentFilter.value as? NoteFilter.Label)?.name.orEmpty()
        if (path.isBlank()) return false
        val parent = if (path == FolderLock.PRIVATE_FOLDER) "" else FolderLock.parent(path)
        val nextFilter = if (parent.isBlank()) NoteFilter.All else NoteFilter.Label(parent)
        KardLeafLog.d(
            CUSTOM_SORT_FLASH_TAG,
            "navigateUpFolder path=$path parent=$parent to=$nextFilter",
        )
        invalidateDashboardScrollIntent()
        _customSortDragModeEnabled.value = false
        _currentFilter.value = nextFilter
        return true
    }

    fun createLabel(
        name: String,
        onDone: (Boolean) -> Unit = {},
    ) {
        if (name.isBlank()) {
            onDone(false)
            return
        }
        viewModelScope.launch {
            val success = runCatching { repository.createLabel(name) }.getOrDefault(false)
            if (success) {
                val current = _tempLabels.value.toMutableSet()
                current.add(name)
                _tempLabels.value = current
            }
            onDone(success)
        }
    }

    fun deleteLabel(
        name: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val success = repository.deleteLabel(name)
            if (success) {
                val current = _tempLabels.value.toMutableSet()
                if (current.remove(name)) {
                    _tempLabels.value = current
                }
                onSuccess()
            } else {
                onError("Label must be empty to delete it")
            }
        }
    }

    fun deleteLabelWithContents(
        name: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val folder = normalizeFolderPath(name)
        if (folder.isBlank()) return
        viewModelScope.launch {
            val success = repository.deleteLabelWithContents(folder)
            if (success) {
                val prefix = "$folder/"
                val current = _tempLabels.value
                    .filterNot { it == folder || it.startsWith(prefix) }
                    .toSet()
                _tempLabels.value = current
                val filter = _currentFilter.value
                if (filter is NoteFilter.Label && (filter.name == folder || filter.name.startsWith(prefix))) {
                    _currentFilter.value = NoteFilter.All
                    persistLastFilter(NoteFilter.All)
                }
                onSuccess()
            } else {
                onError("删除文件夹失败")
            }
        }
    }

    fun deleteNote(
        note: Note,
        onDone: (Boolean) -> Unit = {},
    ) {
        val id = note.id
        _pendingDeleteIds.update { it + id }
        viewModelScope.launch {
            val deleted = repository.deleteNoteWithResult(id)
            releasePendingDeleteIdsAfterDatabaseUpdate(
                requestedIds = setOf(id),
                successIds = if (deleted) setOf(id) else emptySet(),
                deleteForever = false,
            )
            onDone(deleted)
        }
    }

    fun renameNote(
        note: Note,
        title: String,
        onDone: (String?) -> Unit = {},
    ) {
        val trimmed = title.trim()
        if (trimmed.isBlank()) {
            onDone(null)
            return
        }
        val queuedAt = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            FILE_TREE_TRACE_TAG,
            "rename note vm queued pathHash=${note.file.path.hashCode()} titleLength=${trimmed.length}",
        )
        viewModelScope.launch {
            val repositoryStartedAt = SystemClock.elapsedRealtime()
            KardLeafLog.d(
                FILE_TREE_TRACE_TAG,
                "rename note vm start pathHash=${note.file.path.hashCode()} " +
                    "queueElapsed=${repositoryStartedAt - queuedAt}ms",
            )
            val savedPath = runCatching { repository.renameNoteFile(note.file.path, trimmed) }.getOrDefault("")
            if (savedPath.isNotBlank()) {
                val oldNotePath = normalizeNotePath(note.file.path)
                val newNotePath = normalizeNotePath(savedPath)
                _selectedNotes.update { paths ->
                    paths.mapTo(linkedSetOf()) { path -> if (normalizeNotePath(path) == oldNotePath) newNotePath else path }
                }
                _currentNote.update { current ->
                    if (current != null && normalizeNotePath(current.file.path) == oldNotePath) {
                        current.copy(file = java.io.File(newNotePath), title = java.io.File(newNotePath).name.noteBaseName())
                    } else {
                        current
                    }
                }
            }
            KardLeafLog.d(
                FILE_TREE_TRACE_TAG,
                "rename note vm done pathHash=${note.file.path.hashCode()} success=${savedPath.isNotBlank()} " +
                    "repositoryElapsed=${SystemClock.elapsedRealtime() - repositoryStartedAt}ms " +
                    "totalElapsed=${SystemClock.elapsedRealtime() - queuedAt}ms",
            )
            onDone(savedPath.ifBlank { null })
        }
    }

    fun moveNote(
        note: Note,
        targetFolder: String,
        onDone: (String?) -> Unit = {},
    ) {
        viewModelScope.launch {
            val normalizedTarget = normalizeFolderPath(targetFolder)
            val savedPath = runCatching { repository.moveNoteFile(note.file.path, normalizedTarget) }.getOrDefault("")
            if (savedPath.isNotBlank()) {
                val oldNotePath = normalizeNotePath(note.file.path)
                val newNotePath = normalizeNotePath(savedPath)
                _selectedNotes.update { paths ->
                    paths.mapTo(linkedSetOf()) { path -> if (normalizeNotePath(path) == oldNotePath) newNotePath else path }
                }
                _currentNote.update { current ->
                    if (current != null && normalizeNotePath(current.file.path) == oldNotePath) {
                        current.copy(file = java.io.File(newNotePath))
                    } else {
                        current
                    }
                }
            }
            onDone(savedPath.ifBlank { null })
        }
    }

    fun toggleFavorite(note: Note) {
        viewModelScope.launch {
            repository.toggleFavoriteStatus(listOf(note.file.path), !note.isFavorite)
        }
    }

    fun archiveNote(note: Note) {
        viewModelScope.launch {
            repository.archiveNote(note.file.path)
        }
    }

    fun restoreNote(note: Note) {
        viewModelScope.launch {
            repository.restoreNote(note.file.path)
        }
    }

    internal fun saveOnExit(note: Note, oldFile: java.io.File?, trace: EditorBackTrace?) {
        val root = prefsManager.getRootUri()
        val key = oldFile?.let { root to it.path }
        if (key != null) pendingExitSaves[key] = CompletableDeferred()
        submitSave(note, oldFile, saveHistory = true, backTrace = trace) { saved ->
            if (saved == null) failedExitSaves.add(FailedExitSave(root, note, oldFile))
            if (key != null) pendingExitSaves.remove(key)?.complete(saved)
            trace?.mark("callback")
            trace?.report(if (saved != null) "saveComplete" else "saveFailed")
        }
    }

    internal fun resolveFailedExitSave(retry: Boolean) {
        val failed = failedExitSaves.firstOrNull { it.root == prefsManager.getRootUri() } ?: return
        failedExitSaves.remove(failed)
        if (retry) saveOnExit(failed.note, failed.oldFile, null)
    }

    fun saveNote(
        note: Note,
        oldFile: java.io.File? = null,
        saveHistory: Boolean = false,
        onResult: (Boolean) -> Unit = {},
    ) {
        submitSave(note, oldFile, saveHistory, null) { onResult(it != null) }
    }

    private fun submitSave(
        note: Note,
        oldFile: java.io.File?,
        saveHistory: Boolean,
        backTrace: EditorBackTrace?,
        onResult: (Note?) -> Unit,
    ) {
        val request = openNoteRequestVersion
        val revision = editorRevision
        viewModelScope.launch(backTrace ?: kotlin.coroutines.EmptyCoroutineContext) {
            backTrace?.mark("launch")
            activeEditorSaves++
            try {
                KardLeafLog.d(
                    YAML_TAG_TRACE_TAG,
                    "MainViewModel.saveNote start oldFile=${oldFile?.path} noteFile=${note.file.path} title=${note.title} tags=${note.tags} saveHistory=$saveHistory",
                )
                KardLeafLog.d(
                    SAVE_PATH_TRACE_TAG,
                    "vm saveNote start oldFile=${oldFile?.path} noteFile=${note.file.path} noteTitle=${note.title} " +
                        "contentLen=${note.content.length} contentHash=${note.content.hashCode()} " +
                        "previewLen=${note.contentPreview.length} previewHash=${note.contentPreview.hashCode()} saveHistory=$saveHistory",
                )
                val savedPath = repository.saveNote(note, oldFile, saveHistory)
                backTrace?.mark("resumeMain")
                KardLeafLog.d(YAML_TAG_TRACE_TAG, "MainViewModel.saveNote result savedPath=$savedPath oldFile=${oldFile?.path} inputTags=${note.tags}")
                KardLeafLog.d(
                    SAVE_PATH_TRACE_TAG,
                    "vm saveNote result oldFile=${oldFile?.path} savedPath=$savedPath inputTitle=${note.title} " +
                        "inputFile=${note.file.path} contentLen=${note.content.length} contentHash=${note.content.hashCode()} " +
                        "saveHistory=$saveHistory",
                )
                if (savedPath.isNotEmpty()) {
                    val updatedFile = java.io.File(savedPath)
                    val newTitle = updatedFile.name.noteBaseName()
                    val finalNote = note.copy(file = updatedFile, title = newTitle)
                    KardLeafLog.d(
                        YAML_TAG_TRACE_TAG,
                        "MainViewModel.saveNote finalNote path=${finalNote.file.path} title=${finalNote.title} tags=${finalNote.tags}",
                    )
                    KardLeafLog.d(
                        SAVE_PATH_TRACE_TAG,
                        "vm saveNote finalNote oldFile=${oldFile?.path} savedPath=$savedPath finalPath=${finalNote.file.path} " +
                            "finalTitle=${finalNote.title} wasNew=${oldFile == null} editorOpen=${_isEditorOpen.value}",
                    )

                    // 保存到文件夹后，把文件夹路径加入临时标签，使分类标签栏即时显示
                    // 新创建的文件夹，无需等待全量扫描刷新 labels（修复 URL 新建笔记后
                    // 文件夹在标签栏迟迟不出现、需手动下滑才显示的问题）。
                    if (finalNote.folder.isNotBlank()) {
                        val current = _tempLabels.value.toMutableSet()
                        if (current.add(finalNote.folder)) {
                            _tempLabels.value = current
                        }
                    }

                    val current = _currentNote.value
                    val editorOpen = _isEditorOpen.value
                    val wasNewNote = oldFile == null
                    val finalFolder = normalizeFolderPath(finalNote.folder)
                    val finalPath = normalizeNotePath(finalNote.file.path)
                    val finalFolderSettings = prefsManager.getFolderSortSettings(finalFolder)
                    val finalCustomOrder = prefsManager.getFolderCustomOrder(finalFolder)
                    KardLeafLog.d(
                        CUSTOM_SORT_TRACE_TAG,
                        "saveNote outer savedPath=$savedPath finalFolder=$finalFolder finalPath=$finalPath oldFile=${oldFile?.path} current=${current?.file?.path} editorOpen=$editorOpen wasNewNote=$wasNewNote settings=$finalFolderSettings orderBefore=${customSortPathSummary(finalCustomOrder)}",
                    )
                    if (request == openNoteRequestVersion && editorOpen) {
                        if (wasNewNote || current?.file?.path == oldFile?.path) _currentNote.value = finalNote
                        _externalNoteDraft.value = null
                        if (revision == editorRevision) {
                            _editorDirty.value = false
                            _externalConflict.value = null
                        }
                    }
                    if (wasNewNote) {
                        KardLeafLog.d(
                            CUSTOM_SORT_TRACE_TAG,
                            "saveNote outer trigger prepend folder=${finalNote.folder} path=${finalNote.file.path}",
                        )
                        prependNewNoteToFolderCustomOrder(finalNote.folder, finalNote.file.path)
                        if (!isDashboardSearchActive() && noteWillBeVisibleInCurrentFilter(finalNote)) {
                            requestDashboardScroll(
                                reason = DashboardScrollReason.NOTE_CREATED,
                                action = DashboardScrollAction.REVEAL_PATH,
                                targetPath = finalNote.file.path,
                                waitForEditorClose = true,
                            )
                        }
                    } else {
                        KardLeafLog.d(
                            CUSTOM_SORT_TRACE_TAG,
                            "saveNote outer skip prepend wasNewNote=false folder=${finalNote.folder} path=${finalNote.file.path}",
                        )
                    }
                    onResult(finalNote)
                } else {
                    if (FolderLock.encrypted(note.folder) && repository.protectionError.value == null) {
                        repository.protectionError.value = "加密保存失败，请检查密码和文件权限。"
                    }
                    onResult(null)
                }
            } catch (e: Exception) {
                KardLeafLog.e(
                    SAVE_PATH_TRACE_TAG,
                    "vm saveNote failed oldFile=${oldFile?.path} noteFile=${note.file.path} " +
                        "contentLen=${note.content.length} contentHash=${note.content.hashCode()} saveHistory=$saveHistory",
                    e,
                )
                KardLeafLog.e("MainViewModel", "Failed to save note", e)
                if (FolderLock.encrypted(note.folder)) repository.protectionError.value = "加密笔记保存失败，请检查文件和存储权限。"
                onResult(null)
            } finally {
                activeEditorSaves--
            }
        }
    }

    private fun prependNewNoteToFolderCustomOrder(
        folder: String,
        newPath: String,
    ) {
        val normalizedFolder = normalizeFolderPath(folder)
        val normalizedPath = normalizeNotePath(newPath)
        val settings = prefsManager.getFolderSortSettings(normalizedFolder)
        val currentOrder = prefsManager.getFolderCustomOrder(normalizedFolder)
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "prepend enter folder=$folder normalizedFolder=$normalizedFolder path=$newPath normalizedPath=$normalizedPath settings=$settings orderBefore=${customSortPathSummary(currentOrder)}",
        )
        if (normalizedPath.isBlank()) {
            KardLeafLog.d(CUSTOM_SORT_TRACE_TAG, "prepend skip blank path folder=$normalizedFolder")
            return
        }
        if (settings?.order != PrefsManager.SortOrder.CUSTOM) {
            KardLeafLog.d(
                CUSTOM_SORT_TRACE_TAG,
                "prepend skip not custom folder=$normalizedFolder settings=$settings",
            )
            return
        }

        val nextOrder = mutableListOf(normalizedPath)
        currentOrder
            .map(::normalizeNotePath)
            .filter { it.isNotBlank() && it != normalizedPath }
            .distinct()
            .forEach { nextOrder += it }

        prefsManager.saveFolderCustomOrder(normalizedFolder, nextOrder)
        _folderSortVersion.value += 1
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "prepend saved folder=$normalizedFolder orderAfter=${customSortPathSummary(nextOrder)} folderSortVersion=${_folderSortVersion.value}",
        )
    }

    fun setSortOrder(order: PrefsManager.SortOrder) {
        val previousSort = currentDashboardSort()
        val currentFilter = _currentFilter.value
        val folderFilter = currentFilter as? NoteFilter.Label
        val customSortKey = customSortStorageKeyFor(currentFilter)
        val isAllNotesFilter = currentFilter is NoteFilter.All
        val customSortSettings = customSortKey?.let { prefsManager.getFolderSortSettings(it) }
        val customSortName = customSortKey?.let { customSortLogNameFor(currentFilter, it) }
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "setSortOrder request order=$order customTarget=$customSortName recursive=${folderFilter?.recursive} customSettings=$customSortSettings globalOrder=${_sortOrder.value} globalDirection=${_sortDirection.value}",
        )
        if (order == PrefsManager.SortOrder.CUSTOM && customSortKey != null) {
            enableCurrentFolderCustomSort(emptyList())
            return
        } else if (isAllNotesFilter && customSortKey != null && order != PrefsManager.SortOrder.CUSTOM) {
            _customSortDragModeEnabled.value = false
            prefsManager.clearFolderSortSettings(customSortKey)
            _sortOrder.value = order
            prefsManager.saveSortOrder(order)
            _folderSortVersion.value += 1
        } else if (customSortKey != null && customSortSettings != null) {
            if (order != PrefsManager.SortOrder.CUSTOM) {
                _customSortDragModeEnabled.value = false
            }
            prefsManager.saveFolderSortSettings(customSortKey, customSortSettings.copy(order = order))
            _folderSortVersion.value += 1
        } else if (order != PrefsManager.SortOrder.CUSTOM) {
            _customSortDragModeEnabled.value = false
            _sortOrder.value = order
            prefsManager.saveSortOrder(order)
        }
        requestDashboardTopIfSortChanged(previousSort)
    }

    fun enableCurrentFolderCustomSort(initialPaths: Collection<String>) {
        val previousSort = currentDashboardSort()
        val currentFilter = _currentFilter.value
        val customSortKey = customSortStorageKeyFor(currentFilter) ?: return
        val customSortName = customSortLogNameFor(currentFilter, customSortKey)
        val beforeOrder = prefsManager.getFolderCustomOrder(customSortKey)
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "enableCurrentFolderCustomSort enter target=$customSortName initial=${customSortPathSummary(initialPaths)} orderBefore=${customSortPathSummary(beforeOrder)} settingsBefore=${prefsManager.getFolderSortSettings(customSortKey)}",
        )
        if (beforeOrder.isEmpty() && initialPaths.isNotEmpty()) {
            prefsManager.saveFolderCustomOrder(customSortKey, initialPaths)
        }
        val current = prefsManager.getFolderSortSettings(customSortKey)
        val next = (current ?: PrefsManager.FolderSortSettings(PrefsManager.SortOrder.CUSTOM, _sortDirection.value))
            .copy(order = PrefsManager.SortOrder.CUSTOM)
        prefsManager.saveFolderSortSettings(customSortKey, next)
        _folderSortVersion.value += 1
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "enableCurrentFolderCustomSort saved target=$customSortName settingsAfter=$next orderAfter=${customSortPathSummary(prefsManager.getFolderCustomOrder(customSortKey))} folderSortVersion=${_folderSortVersion.value}",
        )
        requestDashboardTopIfSortChanged(previousSort)
    }

    fun saveCurrentFolderCustomSortOrder(paths: Collection<String>) {
        val currentFilter = _currentFilter.value
        val customSortKey = customSortStorageKeyFor(currentFilter) ?: return
        val customSortName = customSortLogNameFor(currentFilter, customSortKey)
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "saveCurrentFolderCustomSortOrder enter target=$customSortName paths=${customSortPathSummary(paths)} settingsBefore=${prefsManager.getFolderSortSettings(customSortKey)}",
        )
        prefsManager.saveFolderCustomOrder(customSortKey, paths)
        val current = prefsManager.getFolderSortSettings(customSortKey)
        val next = (current ?: PrefsManager.FolderSortSettings(PrefsManager.SortOrder.CUSTOM, _sortDirection.value))
            .copy(order = PrefsManager.SortOrder.CUSTOM)
        prefsManager.saveFolderSortSettings(customSortKey, next)
        _folderSortVersion.value += 1
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "saveCurrentFolderCustomSortOrder saved target=$customSortName settingsAfter=$next orderAfter=${customSortPathSummary(prefsManager.getFolderCustomOrder(customSortKey))} folderSortVersion=${_folderSortVersion.value}",
        )
    }

    fun applyCustomSortGlobally() {
        val previousSort = currentDashboardSort()
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "applyCustomSortGlobally enter globalOrder=${_sortOrder.value} globalDirection=${_sortDirection.value} filter=${_currentFilter.value}",
        )
        _sortOrder.value = PrefsManager.SortOrder.CUSTOM
        prefsManager.saveSortOrder(PrefsManager.SortOrder.CUSTOM)
        _folderSortVersion.value += 1
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "applyCustomSortGlobally saved globalOrder=${_sortOrder.value} folderSortVersion=${_folderSortVersion.value}",
        )
        requestDashboardTopIfSortChanged(previousSort)
    }

    fun getFolderSortSettings(folder: String): PrefsManager.FolderSortSettings? {
        val settings = prefsManager.getFolderSortSettings(folder)
        logCustomSortFlash {
            "getFolderSortSettings folder=$folder settings=$settings sortVersion=${_folderSortVersion.value}"
        }
        return settings
    }

    fun getFolderCustomSortOrder(folder: String): List<String> {
        val order = prefsManager.getFolderCustomOrder(folder)
        logCustomSortTrace {
            "getFolderCustomSortOrder folder=$folder order=${customSortPathSummary(order)} settings=${prefsManager.getFolderSortSettings(folder)}"
        }
        return order
    }

    fun getFolderDisplayOrder(parentFolder: String): List<String> {
        val order = prefsManager.getFolderDisplayOrder(parentFolder)
        logFolderNavigationTrace {
            "viewModel getDisplayOrder parent=$parentFolder order=${customSortPathSummary(order)} " +
                "managerOrderVersion=${_folderManagerOrderVersion.value}"
        }
        return order
    }

    fun saveFolderDisplayOrder(
        parentFolder: String,
        folderPaths: Collection<String>,
    ) {
        logFolderNavigationTrace {
            "viewModel saveDisplayOrder enter parent=$parentFolder paths=${customSortPathSummary(folderPaths)} " +
                "managerOrderVersion=${_folderManagerOrderVersion.value}"
        }
        prefsManager.saveFolderDisplayOrder(parentFolder, folderPaths)
        _folderManagerOrderVersion.value += 1
        logFolderNavigationTrace {
            "viewModel saveDisplayOrder done parent=$parentFolder paths=${customSortPathSummary(folderPaths)} " +
                "managerOrderVersion=${_folderManagerOrderVersion.value}"
        }
    }

    fun setSortDirection(direction: PrefsManager.SortDirection) {
        val previousSort = currentDashboardSort()
        val currentFilter = _currentFilter.value
        val customSortKey = customSortStorageKeyFor(currentFilter)
        val customSortSettings = customSortKey?.let { prefsManager.getFolderSortSettings(it) }
        if (currentFilter !is NoteFilter.All && customSortKey != null && customSortSettings != null) {
            prefsManager.saveFolderSortSettings(customSortKey, customSortSettings.copy(direction = direction))
            _folderSortVersion.value += 1
        } else {
            _sortDirection.value = direction
            prefsManager.saveSortDirection(direction)
        }
        requestDashboardTopIfSortChanged(previousSort)
    }

    fun setCurrentFolderSortOverrideEnabled(enabled: Boolean) {
        val previousSort = currentDashboardSort()
        val folder = (_currentFilter.value as? NoteFilter.Label)?.name ?: return
        if (enabled) {
            val current = prefsManager.getFolderSortSettings(folder)
            prefsManager.saveFolderSortSettings(
                folder,
                current ?: PrefsManager.FolderSortSettings(_sortOrder.value, _sortDirection.value),
            )
        } else {
            prefsManager.clearFolderSortSettings(folder)
        }
        _folderSortVersion.value += 1
        requestDashboardTopIfSortChanged(previousSort)
    }

    fun setViewMode(mode: PrefsManager.ViewMode) {
        _viewMode.value = mode
        prefsManager.saveViewMode(mode)
    }

    fun reloadCustomSettings() {
        _sortOrder.value = prefsManager.getSortOrder()
        _sortDirection.value = prefsManager.getSortDirection()
        _trashSortOrder.value = prefsManager.getTrashSortOrder()
        _viewMode.value = prefsManager.getViewMode()
        _cardDensity.value = prefsManager.getCardDensity()
        _showYamlTagsOnLooseCards.value = prefsManager.isLooseCardYamlTagsVisible()
        _showModifiedDateOnCards.value = prefsManager.isModifiedDateOnCardsVisible()
        _cardModifiedDateFormat.value = prefsManager.getCardModifiedDateFormat()
        _showNoteTitleOnCards.value = prefsManager.isNoteTitleOnCardsVisible()
        _showDateFilenameTitleOnCards.value = prefsManager.isDateFilenameTitleOnCardsVisible()
        _customHiddenFilenamePatterns.value = prefsManager.getCustomHiddenFilenamePatterns()
        _selectionToolbarItemOrder.value = prefsManager.getSelectionToolbarItemOrder()
        _selectionToolbarMoreItems.value = prefsManager.getSelectionToolbarMoreItems()
        _selectionToolbarHiddenItems.value = prefsManager.getSelectionToolbarHiddenItems()
        _homeActionStyle.value = prefsManager.getHomeActionStyle()
        _homeBottomToolbarItemOrder.value = prefsManager.getHomeBottomToolbarItemOrder()
        _homeBottomToolbarHiddenItems.value = prefsManager.getHomeBottomToolbarHiddenItems()
        _homeBottomToolbarButtonSizeDp.value = prefsManager.getHomeBottomToolbarButtonSizeDp()
        _hiddenFoldersVersion.value += 1
        viewModelScope.launch {
            repository.refreshNotes()
        }
    }

    fun onSearchQueryChanged(query: String) {
        KardLeafLog.d(SEARCH_TRACE_TAG, "ui query changed ${SearchQueryUtils.describeForLog(query)}")
        invalidateDashboardScrollIntent()
        _searchQuery.value = query
    }

    fun setSearchMatchCase(enabled: Boolean) {
        invalidateDashboardScrollIntent()
        _searchOptions.update { it.copy(matchCase = enabled) }
    }

    fun setSearchUseRegex(enabled: Boolean) {
        invalidateDashboardScrollIntent()
        _searchOptions.update { it.copy(useRegex = enabled) }
    }

    fun setSearchMatchTitle(enabled: Boolean): Boolean {
        invalidateDashboardScrollIntent()
        _searchOptions.update { if (enabled || it.matchContent) it.copy(matchTitle = enabled) else it }
        return _searchOptions.value.matchTitle
    }

    fun setSearchMatchContent(enabled: Boolean): Boolean {
        invalidateDashboardScrollIntent()
        _searchOptions.update { if (enabled || it.matchTitle) it.copy(matchContent = enabled) else it }
        return _searchOptions.value.matchContent
    }

    fun setSearchTag(tag: String?) {
        invalidateDashboardScrollIntent()
        _searchOptions.update { it.copy(tag = tag) }
    }

    fun setSearchFolder(folder: String?) {
        invalidateDashboardScrollIntent()
        _searchOptions.update { it.copy(folder = folder) }
    }

    fun resetSearchFilters() {
        invalidateDashboardScrollIntent()
        _searchOptions.value = NoteSearchOptions()
    }

    fun clearSearch() {
        _searchQuery.value = ""
        resetSearchFilters()
    }

    private val _selectedNotes = MutableStateFlow<Set<String>>(emptySet())
    val selectedNotes: StateFlow<Set<String>> = _selectedNotes.asStateFlow()

    fun toggleSelection(note: Note) {
        val current = _selectedNotes.value.toMutableSet()
        if (current.contains(note.file.path)) {
            current.remove(note.file.path)
        } else {
            current.add(note.file.path)
        }
        _selectedNotes.value = current
    }

    fun clearSelection() {
        _selectedNotes.value = emptySet()
    }

    fun mergeSelectedNotes(
        selectedSnapshot: List<Note> = emptyList(),
        options: MergeNotesOptions = MergeNotesOptions(),
        onDone: (MergeNotesResult) -> Unit = {},
    ) {
        val selectedIds = (selectedSnapshot.map { it.file.path } + _selectedNotes.value.toList()).distinct()
        if (selectedIds.size < 2) {
            val sourceCount = (selectedIds.size - 1).coerceAtLeast(0)
            onDone(MergeNotesResult(sourceCount = sourceCount, failedSourceCount = sourceCount))
            return
        }
        clearSelection()
        viewModelScope.launch {
            val result = try {
                repository.mergeNotes(selectedIds, options)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                KardLeafLog.e("KardLeafMerge", "mergeSelectedNotes failed", error)
                MergeNotesResult(
                    sourceCount = selectedIds.size - 1,
                    failedSourceCount = selectedIds.size - 1,
                )
            }
            onDone(result)
        }
    }

    fun deleteSelectedNotes(
        onDone: (RoomNoteRepository.DeleteNotesResult) -> Unit = {},
    ) {
        val selectedIds = _selectedNotes.value.toList()
        if (selectedIds.isEmpty()) return
        val deleteForever = _currentFilter.value is NoteFilter.Trash
        clearSelection()
        val pendingIds = selectedIds.toSet()
        _pendingDeleteIds.update { it + pendingIds }
        pendingNoteUndo = null
        pendingNoteUndoJob = viewModelScope.launch {
            val result = if (deleteForever) {
                repository.deleteTrashedNotesPermanentlyWithResult(selectedIds)
            } else {
                repository.deleteNotesWithResult(selectedIds)
            }
            releasePendingDeleteIdsAfterDatabaseUpdate(
                requestedIds = pendingIds,
                successIds = result.successIds.toSet(),
                deleteForever = deleteForever,
            )
            pendingNoteUndo = if (!deleteForever && result.restorableIds.isNotEmpty()) {
                PendingNoteUndo.Restore(result.restorableIds)
            } else {
                null
            }
            onDone(result)
        }
    }

    fun archiveSelectedNotes() {
        val selectedIds = _selectedNotes.value.toList()
        if (selectedIds.isEmpty()) return
        pendingNoteUndo = PendingNoteUndo.Restore(selectedIds)
        clearSelection()
        pendingNoteUndoJob = viewModelScope.launch {
            repository.archiveNotes(selectedIds)
        }
    }

    fun restoreSelectedNotes() {
        val selectedIds = _selectedNotes.value.toList()
        clearSelection()
        viewModelScope.launch {
            selectedIds.forEach { repository.restoreNote(it) }
        }
    }

    fun moveSelectedNotes(
        targetLabel: String,
        onDone: (moved: Int, skipped: Int) -> Unit,
    ) {
        val selectedIds = _selectedNotes.value.toSet()
        if (selectedIds.isEmpty() || !repository.canRead(targetLabel)) {
            onDone(0, selectedIds.size)
            return
        }
        if (FolderLock.encrypted(targetLabel) && selectedIds.any { !it.isJenc() } && repository.markorPasswords.isEmpty()) {
            markorResult.value = "移动到加密分类需要默认加密密码，请先添加密码后重试。"
            manageMarkorPasswords()
            return
        }
        pendingNoteUndo = null
        clearSelection()

        pendingNoteUndoJob = viewModelScope.launch {
            val moves = try {
                val notes = allNotes.first().filter { it.file.path in selectedIds }
                repository.moveNotesWithResult(notes, targetLabel)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                KardLeafLog.e("MainViewModel", "moveSelectedNotes failed", error)
                emptyList()
            }
            if (moves.isNotEmpty()) {
                if (targetLabel.isNotBlank()) _tempLabels.update { it + targetLabel }
                pendingNoteUndo = PendingNoteUndo.MoveBack(moves)
            }
            onDone(moves.size, selectedIds.size - moves.size)
            if (moves.isNotEmpty()) runCatching { repository.refreshNotes() }
        }
    }


    fun duplicateSelectedNotes(
        targetFolder: String,
        onDone: (Int) -> Unit = {},
    ) {
        val selectedIds = _selectedNotes.value.toSet()
        if (selectedIds.isEmpty()) return
        if ((FolderLock.encrypted(targetFolder) || selectedIds.any { it.isJenc() }) && repository.markorPasswords.isEmpty()) {
            markorResult.value = "复制加密笔记或复制到加密分类需要默认密码，请先添加密码后重试。"
            manageMarkorPasswords()
            return
        }
        clearSelection()

        viewModelScope.launch {
            val normalizedTargetFolder = normalizeFolderPath(targetFolder)
            val allNotesList = allNotes.first()
            val selectedNotes = allNotesList.filter { it.file.path in selectedIds && !it.isArchived && !it.isTrashed }
            val existingTitles = allNotesList
                .filter { normalizeFolderPath(it.folder) == normalizedTargetFolder && !it.isTrashed }
                .map { it.title }
                .toMutableSet()
            var copiedCount = 0
            var firstCopiedNote: Note? = null
            val copiedPathPairs = mutableListOf<Pair<String, String>>()
            val folderNotesBeforeCopy = allNotesList.filter { note ->
                normalizeFolderPath(note.folder) == normalizedTargetFolder && !note.isArchived && !note.isTrashed
            }

            selectedNotes.forEach { note ->
                val sourceNote = repository.getNoteForEditor(note.file.path)
                    ?: if (note.file.name.isJenc() || FolderLock.encrypted(normalizedTargetFolder)) return@forEach else note
                val copyTitle = buildDuplicateNoteTitle(sourceNote.title, existingTitles)
                existingTitles.add(copyTitle)
                val copiedPath = joinPath(normalizedTargetFolder, copyTitle + sourceNote.file.name.noteSuffix())
                val savedPath = repository.saveNote(
                    sourceNote.copy(
                        file = java.io.File(copiedPath),
                        title = copyTitle,
                        isArchived = false,
                        isTrashed = false,
                        deletedAt = null,
                    ),
                    oldFile = null,
                    saveHistory = false,
                )
                if (savedPath.isNotEmpty()) {
                    copiedCount += 1
                    if (firstCopiedNote == null) {
                        firstCopiedNote = sourceNote.copy(
                            file = java.io.File(savedPath),
                            title = java.io.File(savedPath).name.noteBaseName(),
                            isArchived = false,
                            isTrashed = false,
                            deletedAt = null,
                        )
                    }
                    copiedPathPairs += normalizeNotePath(note.file.path) to normalizeNotePath(savedPath)
                }
            }

            if (copiedCount < selectedNotes.size && FolderLock.encrypted(normalizedTargetFolder)) {
                markorResult.value = "部分笔记未能复制到加密分类，请检查源文件、密码和存储权限。"
            }
            if (copiedPathPairs.isNotEmpty()) {
                appendCopiedNotesToFolderCustomOrder(
                    folder = normalizedTargetFolder,
                    folderNotesBeforeCopy = folderNotesBeforeCopy,
                    copiedPathPairs = copiedPathPairs,
                )
            }

            if (normalizedTargetFolder.isNotBlank() && copiedCount > 0) {
                val current = _tempLabels.value.toMutableSet()
                current.add(normalizedTargetFolder)
                _tempLabels.value = current
            }
            firstCopiedNote?.takeIf { !isDashboardSearchActive() && noteWillBeVisibleInCurrentFilter(it) }?.let { copiedNote ->
                requestDashboardScroll(
                    reason = DashboardScrollReason.NOTE_DUPLICATED,
                    action = DashboardScrollAction.REVEAL_PATH,
                    targetPath = copiedNote.file.path,
                )
            }
            onDone(copiedCount)
        }
    }

    private fun noteWillBeVisibleInCurrentFilter(note: Note): Boolean {
        val filter = _currentFilter.value
        if (filter !is NoteFilter.Trash && filter !is NoteFilter.QuickNotes && isHiddenFolderPath(note.folder)) {
            return false
        }
        return when (filter) {
            NoteFilter.All,
            NoteFilter.Recent -> !note.isArchived && !note.isTrashed
            NoteFilter.Favorites -> note.isFavorite && !note.isArchived && !note.isTrashed
            is NoteFilter.Random -> !note.isArchived && !note.isTrashed
            NoteFilter.QuickNotes ->
                note.folder == PrefsManager.DEFAULT_QUICK_NOTE_FOLDER_NAME ||
                    note.folder == PrefsManager.LEGACY_DRAFT_FOLDER_NAME
            is NoteFilter.Label -> {
                val folder = normalizeFolderPath(filter.name)
                val noteFolder = normalizeFolderPath(note.folder)
                !note.isArchived && !note.isTrashed &&
                    (noteFolder == folder || (filter.recursive && noteFolder.startsWith("$folder/")))
            }
            NoteFilter.Archive -> note.isArchived && !note.isTrashed
            NoteFilter.Trash -> note.isTrashed
            is NoteFilter.YamlTag -> filter.name in note.tags && !note.isArchived && !note.isTrashed
        }
    }

    private fun buildDuplicateNoteTitle(
        sourceTitle: String,
        existingTitles: Set<String>,
    ): String {
        val normalizedSourceTitle = sourceTitle.trim().ifBlank { "Untitled" }
        val duplicateTitleRegex = Regex(".*~副本(?:\\d+)?(?:~\\d+)*$")
        val appendSerialOnly = duplicateTitleRegex.matches(normalizedSourceTitle)

        var index = 1
        var copyTitle = if (appendSerialOnly) {
            "$normalizedSourceTitle~$index"
        } else {
            "$normalizedSourceTitle~副本$index"
        }
        while (copyTitle in existingTitles) {
            index += 1
            copyTitle = if (appendSerialOnly) {
                "$normalizedSourceTitle~$index"
            } else {
                "$normalizedSourceTitle~副本$index"
            }
        }
        return copyTitle
    }

    private fun appendCopiedNotesToFolderCustomOrder(
        folder: String,
        folderNotesBeforeCopy: List<Note>,
        copiedPathPairs: List<Pair<String, String>>,
    ) {
        val currentOrder = prefsManager.getFolderCustomOrder(folder)
        val isCustomSortFolder =
            prefsManager.getFolderSortSettings(folder)?.order == PrefsManager.SortOrder.CUSTOM
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "appendCopy enter folder=$folder isCustomSortFolder=$isCustomSortFolder beforeNotes=${customSortNoteSummary(folderNotesBeforeCopy)} copied=$copiedPathPairs orderBefore=${customSortPathSummary(currentOrder)}",
        )
        if (currentOrder.isEmpty() && !isCustomSortFolder) {
            KardLeafLog.d(CUSTOM_SORT_TRACE_TAG, "appendCopy skip folder=$folder orderEmpty=true notCustom=true")
            return
        }

        val visibleOrder = sortByCustomFolderOrder(folderNotesBeforeCopy, folder)
            .map { normalizeNotePath(it.file.path) }
            .filter { it.isNotBlank() }
            .distinct()
        val nextOrder = if (currentOrder.isEmpty() && isCustomSortFolder) {
            visibleOrder.toMutableList()
        } else {
            currentOrder
                .map(::normalizeNotePath)
                .filter { it.isNotBlank() }
                .distinct()
                .toMutableList()
        }

        copiedPathPairs.forEach { (sourcePathRaw, copyPathRaw) ->
            val sourcePath = normalizeNotePath(sourcePathRaw)
            val copyPath = normalizeNotePath(copyPathRaw)
            if (sourcePath.isBlank() || copyPath.isBlank()) return@forEach

            nextOrder.remove(copyPath)
            val sourceIndex = nextOrder.indexOf(sourcePath).takeIf { it >= 0 }
                ?: insertMissingSourceIntoCustomOrder(
                    nextOrder = nextOrder,
                    visibleOrder = visibleOrder,
                    sourcePath = sourcePath,
                )

            val insertIndex = (sourceIndex + 1).coerceAtMost(nextOrder.size)
            nextOrder.add(insertIndex, copyPath)
        }

        prefsManager.saveFolderCustomOrder(folder, nextOrder)
        _folderSortVersion.value += 1
        KardLeafLog.d(
            CUSTOM_SORT_TRACE_TAG,
            "appendCopy saved folder=$folder orderAfter=${customSortPathSummary(nextOrder)} folderSortVersion=${_folderSortVersion.value}",
        )
    }

    private fun insertMissingSourceIntoCustomOrder(
        nextOrder: MutableList<String>,
        visibleOrder: List<String>,
        sourcePath: String,
    ): Int {
        val visibleIndex = visibleOrder.indexOf(sourcePath)
        if (visibleIndex < 0) {
            nextOrder += sourcePath
            return nextOrder.lastIndex
        }

        val nextVisiblePath = visibleOrder
            .drop(visibleIndex + 1)
            .firstOrNull { it in nextOrder }
        val insertIndex = nextVisiblePath
            ?.let { nextOrder.indexOf(it).takeIf { index -> index >= 0 } }
            ?: nextOrder.size
        nextOrder.add(insertIndex, sourcePath)
        return insertIndex
    }

    internal fun undoLastNoteAction(undo: PendingNoteUndo) {
        val runningJob = pendingNoteUndoJob
        viewModelScope.launch {
            runningJob?.join()
            if (pendingNoteUndo !== undo) return@launch
            pendingNoteUndo = null
            pendingNoteUndoJob = null
            when (undo) {
                is PendingNoteUndo.Restore -> {
                    undo.noteIds.forEach { repository.restoreNote(it) }
                }
                is PendingNoteUndo.MoveBack -> {
                    undo.moves.forEach { move ->
                        val movedNote = repository.getCachedNote(move.newPath)
                        if (movedNote != null) {
                            repository.moveNotes(listOf(movedNote), folderFromPath(move.oldPath))
                        }
                    }
                }
            }
        }
    }

    private fun folderFromPath(path: String): String =
        path.substringBeforeLast("/", missingDelimiterValue = "")

    private fun joinPath(
        folder: String,
        fileName: String,
    ): String = if (folder.isBlank()) fileName else "$folder/$fileName"

    fun togglePinSelectedNotes() {
        val selectedIds = _selectedNotes.value.toList()
        clearSelection()

        viewModelScope.launch {
            val allNotesList = allNotes.first()
            val notesToUpdate = allNotesList.filter { selectedIds.contains(it.file.path) }
            val shouldPin = notesToUpdate.any { !it.isPinned }
            repository.togglePinStatus(selectedIds, shouldPin)
        }
    }

    fun addTagsToSelectedNotes(
        tags: Collection<String>,
        onDone: (successCount: Int, failedCount: Int) -> Unit = { _, _ -> },
    ) {
        val selectedIds = _selectedNotes.value.toList()
        val normalizedTags = NoteFormatUtils.normalizeTags(tags)
        if (selectedIds.isEmpty() || normalizedTags.isEmpty()) return
        clearSelection()
        viewModelScope.launch {
            val notesByPath = allNotesIncludingHidden.first().associateBy { it.file.path }
            var successCount = 0
            var failedCount = 0
            selectedIds.forEach { noteId ->
                val note = notesByPath[noteId]
                if (note == null) {
                    failedCount++
                    return@forEach
                }
                val mergedTags = NoteFormatUtils.normalizeTags(note.tags + normalizedTags)
                KardLeafLog.d(YAML_TAG_TRACE_TAG, "addTagsToSelectedNotes noteId=$noteId currentTags=${note.tags} inputTags=$normalizedTags mergedTags=$mergedTags")
                val updated = try {
                    repository.updateNoteTags(noteId, mergedTags)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    KardLeafLog.e(YAML_TAG_TRACE_TAG, "addTagsToSelectedNotes failed noteId=$noteId", error)
                    false
                }
                if (updated) successCount++ else failedCount++
            }
            if (successCount > 0) {
                try {
                    repository.refreshNotes()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    KardLeafLog.e(YAML_TAG_TRACE_TAG, "addTagsToSelectedNotes refresh failed", error)
                }
            }
            onDone(successCount, failedCount)
        }
    }

    fun renameYamlTag(
        oldTag: String,
        newTag: String,
        onDone: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val changed = repository.renameYamlTag(oldTag, newTag)
            if (changed) repository.refreshNotes()
            onDone(changed)
        }
    }

    fun deleteYamlTag(
        tag: String,
        onDone: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val changed = repository.deleteYamlTag(tag)
            if (changed) repository.refreshNotes()
            onDone(changed)
        }
    }

    fun getNoteHistory(noteId: String): Flow<List<NoteHistory>> = editorViewModel.getNoteHistory(noteId)


    fun getNoteRemarks(noteId: String): Flow<List<NoteRemark>> = editorViewModel.getNoteRemarks(noteId)

    suspend fun getNoteFrontMatterProperties(noteId: String): List<NoteFormatUtils.FrontMatterProperty> =
        editorViewModel.getNoteFrontMatterProperties(noteId)

    suspend fun getNoteForProperties(noteId: String): Note? =
        editorViewModel.getNoteForProperties(noteId)

    fun updateNoteTimestamps(
        noteId: String,
        createdAtMs: Long,
        updatedAtMs: Long,
        onComplete: (Note?) -> Unit = {},
    ) = editorViewModel.updateNoteTimestamps(noteId, createdAtMs, updatedAtMs) { updated ->
        if (updated != null && _currentNote.value?.id == noteId) {
            _currentNote.value = updated
        }
        onComplete(updated)
    }

    suspend fun getFullNoteForShare(noteId: String): Note? =
        editorViewModel.getFullNoteForShare(noteId)

    suspend fun getFullNotesForShare(notes: List<Note>): List<Note>? = editorViewModel.getFullNotesForShare(notes)

    suspend fun getFullNotesForGallery(notes: List<Note>): List<Note> = editorViewModel.getFullNotesForGallery(notes)

    suspend fun getNoteTextStatsForProperties(noteId: String): NoteTextStats =
        editorViewModel.getNoteTextStatsForProperties(noteId)

    fun addNoteRemark(
        noteId: String,
        content: String,
        onComplete: () -> Unit = {},
    ) = editorViewModel.addNoteRemark(noteId, content, onComplete)

    fun updateNoteRemark(
        remarkId: Long,
        content: String,
        onComplete: () -> Unit = {},
    ) = editorViewModel.updateNoteRemark(remarkId, content, onComplete)

    fun deleteNoteRemark(remarkId: Long) = editorViewModel.deleteNoteRemark(remarkId)

    suspend fun getRemarkNoteSummaries(): List<NoteRecordSummary> = editorViewModel.getRemarkNoteSummaries()

    suspend fun getHistoryNoteSummaries(): List<NoteRecordSummary> = editorViewModel.getHistoryNoteSummaries()

    fun deleteNoteHistory(historyId: Long) = editorViewModel.deleteNoteHistory(historyId)

    fun restoreNoteHistory(
        noteId: String,
        historyId: Long,
        currentDraft: Note? = null,
    ) {
        viewModelScope.launch {
            val activeNoteId =
                if (currentDraft != null && _currentNote.value != null) {
                    repository.saveNote(currentDraft, _currentNote.value!!.file, saveHistory = false).ifBlank { noteId }
                } else {
                    noteId
                }
            val savedPath = repository.restoreNoteHistory(activeNoteId, historyId)
            if (savedPath.isNotEmpty()) {
                repository.getNote(savedPath)?.let { restored ->
                    _currentNote.value = restored
                }
            }
        }
    }

    suspend fun getHistoryCleanupPreview(keep: Int): List<HistoryCleanupPreview> =
        editorViewModel.getHistoryCleanupPreview(keep)

    fun cleanupOldHistoryVersions() = editorViewModel.cleanupOldHistoryVersions()

    fun renameLabel(
        oldPath: String,
        newPath: String,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        if (oldPath.isBlank() || newPath.isBlank() || oldPath == newPath) return
        val queuedAt = SystemClock.elapsedRealtime()
        KardLeafLog.d(
            FILE_TREE_TRACE_TAG,
            "rename folder vm queued oldHash=${oldPath.hashCode()} newHash=${newPath.hashCode()}",
        )
        viewModelScope.launch {
            val repositoryStartedAt = SystemClock.elapsedRealtime()
            KardLeafLog.d(
                FILE_TREE_TRACE_TAG,
                "rename folder vm start oldHash=${oldPath.hashCode()} newHash=${newPath.hashCode()} " +
                    "queueElapsed=${repositoryStartedAt - queuedAt}ms",
            )
            val encrypting = FolderLock.encrypted(newPath) && !FolderLock.encrypted(oldPath)
            if (encrypting && markorProgress.value != null) {
                onError("请等待当前转换完成")
                return@launch
            }
            if (encrypting) markorProgress.value = MarkorProgress("正在移动并加密…", newPath)
            val success = try {
                repository.renameLabel(oldPath, newPath) { done, total ->
                    markorProgress.value = MarkorProgress("正在加密 · $done / $total 篇", newPath)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onError(if (e is IllegalStateException) e.message.orEmpty() else "文件夹重命名或移动失败")
                return@launch
            } finally {
                if (encrypting) markorProgress.value = null
            }
            if (success) {
                _folderManagerOrderVersion.value++
                val current = _tempLabels.value.toMutableSet()
                val oldPrefix = "$oldPath/"
                val renamedTempLabels =
                    current.map { label ->
                        when {
                            label == oldPath -> newPath
                            label.startsWith(oldPrefix) -> newPath + label.removePrefix(oldPath)
                            else -> label
                        }
                    }.toSet()
                _tempLabels.value = renamedTempLabels
                _selectedNotes.update { paths ->
                    paths.mapTo(linkedSetOf()) { path -> remapTreePath(path, oldPath, newPath) }
                }
                _currentNote.update { current ->
                    current?.let { note ->
                        val renamedPath = remapTreePath(normalizeNotePath(note.file.path), oldPath, newPath)
                        if (renamedPath == normalizeNotePath(note.file.path)) note else note.copy(file = java.io.File(renamedPath))
                    }
                }

                val filter = _currentFilter.value
                if (filter is NoteFilter.Label) {
                    val filterPath = filter.name
                    val newFilter =
                        when {
                            filterPath == oldPath -> newPath
                            filterPath.startsWith(oldPrefix) -> newPath + filterPath.removePrefix(oldPath)
                            else -> null
                        }
                    if (newFilter != null) {
                        setFilter(NoteFilter.Label(newFilter))
                    }
                }
                onSuccess()
            } else {
                onError("文件夹重命名或移动失败")
            }
            KardLeafLog.d(
                FILE_TREE_TRACE_TAG,
                "rename folder vm done oldHash=${oldPath.hashCode()} newHash=${newPath.hashCode()} success=$success " +
                    "repositoryElapsed=${SystemClock.elapsedRealtime() - repositoryStartedAt}ms " +
                    "totalElapsed=${SystemClock.elapsedRealtime() - queuedAt}ms",
            )
        }
    }

    private fun remapTreePath(path: String, oldPath: String, newPath: String): String =
        when {
            path == oldPath -> newPath
            path.startsWith("$oldPath/") -> newPath + path.removePrefix(oldPath)
            else -> path
        }

    fun toggleFavoriteSelectedNotes() {
        val selectedIds = _selectedNotes.value.toList()
        clearSelection()

        viewModelScope.launch {
            val allNotesList = allNotes.first()
            val notesToUpdate = allNotesList.filter { selectedIds.contains(it.file.path) }
            val shouldFavorite = notesToUpdate.any { !it.isFavorite }
            repository.toggleFavoriteStatus(selectedIds, shouldFavorite)
        }
    }

    fun togglePinNote(note: Note) {
        if (note.isArchived || note.isTrashed) return
        viewModelScope.launch {
            repository.togglePinStatus(listOf(note.file.path), !note.isPinned)
        }
    }

    fun emptyTrash() {
        viewModelScope.launch {
            repository.emptyTrash()
        }
    }

    private suspend fun cleanupExpiredTrashIfNeeded() {
        val days = prefsManager.getTrashAutoCleanDays()
        if (days > 0) {
            repository.cleanupExpiredTrash(days)
        }
    }

    suspend fun preparePreviewMarkdown(
        markdown: String,
        currentFolder: String,
    ): String = editorViewModel.preparePreviewMarkdown(markdown, currentFolder)

    suspend fun importAttachment(uri: Uri, folder: String) = editorViewModel.importAttachment(uri, folder)
    suspend fun resolvePreviewAttachments(markdown: String, folder: String) = editorViewModel.resolvePreviewAttachments(markdown, folder)

    suspend fun importImage(
        uri: Uri,
        currentFolder: String,
    ): String = editorViewModel.importImage(uri, currentFolder)

    suspend fun getImageImportTooLargeMessage(uri: Uri): String? =
        editorViewModel.getImageImportTooLargeMessage(uri)

    suspend fun importDrawingImage(
        bitmap: Bitmap,
        drawingSource: String,
        currentFolder: String,
    ): String = editorViewModel.importDrawingImage(bitmap, drawingSource, currentFolder)

    suspend fun updateDrawingImage(
        bitmap: Bitmap,
        drawingSource: String,
        currentFolder: String,
        reference: String,
    ): Boolean = editorViewModel.updateDrawingImage(bitmap, drawingSource, currentFolder, reference)

    suspend fun loadDrawingSource(
        currentFolder: String,
        reference: String,
    ): String? = editorViewModel.loadDrawingSource(currentFolder, reference)

    suspend fun loadImageViewerResource(
        currentFolder: String,
        reference: String,
    ): RoomNoteRepository.ImageViewerResource? = editorViewModel.loadImageViewerResource(currentFolder, reference)

    suspend fun loadImageEditorResource(
        currentFolder: String,
        resource: RoomNoteRepository.ImageViewerResource,
    ): RoomNoteRepository.ImageEditorResource? = editorViewModel.loadImageEditorResource(currentFolder, resource)

    suspend fun saveImageAnnotation(
        currentFolder: String,
        resource: RoomNoteRepository.ImageEditorResource,
        bitmap: android.graphics.Bitmap,
        drawingSource: String,
    ): RoomNoteRepository.ImageAnnotationSaveResult? =
        editorViewModel.saveImageAnnotation(currentFolder, resource, bitmap, drawingSource)

    suspend fun resolveMarkdownImageDataUris(
        markdown: String,
        currentFolder: String,
    ): List<RoomNoteRepository.NoteImage> = editorViewModel.resolveMarkdownImageDataUris(markdown, currentFolder)

    suspend fun resolveNoteImages(note: Note): List<RoomNoteRepository.NoteImage> =
        editorViewModel.resolveNoteImages(note)

    suspend fun resolveNoteThumbnailBitmap(note: Note): android.graphics.Bitmap? = editorViewModel.resolveNoteThumbnailBitmap(note)

    suspend fun resolveImageThumbnailBitmap(
        note: Note,
        reference: String,
    ): android.graphics.Bitmap? = editorViewModel.resolveImageThumbnailBitmap(note, reference)

    fun peekNoteThumbnailBitmap(note: Note): android.graphics.Bitmap? = editorViewModel.peekNoteThumbnailBitmap(note)

    fun peekImageThumbnailBitmap(
        note: Note,
        reference: String,
    ): android.graphics.Bitmap? = editorViewModel.peekImageThumbnailBitmap(note, reference)

    private fun persistLastFilter(filter: NoteFilter) {
        when (filter) {
            is NoteFilter.All -> {
                prefsManager.saveLastFilterType("ALL")
            }
            is NoteFilter.Label -> {
                prefsManager.saveLastFilterType("LABEL")
                prefsManager.saveLastFilterLabel(filter.name)
            }
            is NoteFilter.YamlTag -> {
                prefsManager.saveLastFilterType("YAML_TAG")
                prefsManager.saveLastFilterLabel(filter.name)
            }
            is NoteFilter.Favorites -> {
                prefsManager.saveLastFilterType("FAVORITES")
            }
            is NoteFilter.QuickNotes -> {
                prefsManager.saveLastFilterType("DRAFTS")
            }
            is NoteFilter.Recent -> {
                prefsManager.saveLastFilterType("RECENT")
            }
            // 不记住 Trash / Archive
            else -> {}
        }
    }

    companion object {
        private fun restoreLastFilter(prefsManager: PrefsManager): NoteFilter {
            // 优先级：恢复上次标签 > 默认启动标签 > 全部笔记
            if (prefsManager.isRestoreLastFilterEnabled()) {
                return when (prefsManager.getLastFilterType()) {
                    "LABEL" -> {
                        val label = prefsManager.getLastFilterLabel()
                        if (label.isNotBlank()) NoteFilter.Label(label) else NoteFilter.All
                    }
                    "YAML_TAG" -> {
                        val tag = prefsManager.getLastFilterLabel()
                        if (tag.isNotBlank()) NoteFilter.YamlTag(tag) else NoteFilter.All
                    }
                    "FAVORITES" -> NoteFilter.Favorites
                    "DRAFTS" -> NoteFilter.QuickNotes
                    "RECENT" -> NoteFilter.Recent
                    else -> NoteFilter.All
                }
            }
            val defaultLabel = prefsManager.getDefaultStartLabel()
            if (defaultLabel.isNotBlank()) {
                return NoteFilter.Label(defaultLabel)
            }
            return NoteFilter.All
        }
    }
}

private fun NoteSearchMatch.toDashboardSearchMatch(): SearchMatch =
    SearchMatch(
        scope = scope,
        snippet = snippet.ifEmpty { "正文中命中，打开笔记查看完整内容" },
        startOffset = startOffset,
        matchedText = matchedText,
    )
