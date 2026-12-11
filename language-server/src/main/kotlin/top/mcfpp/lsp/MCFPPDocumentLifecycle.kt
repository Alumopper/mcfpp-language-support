package top.mcfpp.lsp

import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionList
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.DidSaveTextDocumentParams
import org.eclipse.lsp4j.DocumentFormattingParams
import org.eclipse.lsp4j.DocumentRangeFormattingParams
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.MessageType
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import top.mcfpp.language.MniSymbolSnapshot
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class MCFPPDocumentLifecycle(private val server: MCFPPLanguageServer) {
    private class OpenDocument(val text: String, val version: Int) {
        val normalizedText = text.replace("\r\n", "\n")
        var targetVersion: String? = null
        var parsed: CompletableFuture<MCFPPDocumentAnalysis>? = null
        var completionScope: CompletableFuture<MCFPPDocumentAnalysis?>? = null
    }

    private val documents = ConcurrentHashMap<String, OpenDocument>()

    private val analyses = ConcurrentHashMap<String, MCFPPDocumentAnalysis>()

    private val projectIndex = MCFPPProjectIndex()
    val workspace = MCFPPWorkspaceView(projectIndex) { analyses }
    val diagnosticsAndTokens = MCFPPDiagnosticsAndTokensHandler(workspace, server.sourceInspections)


    private val projectRefreshLock = Any()

    private val dependentDiagnosticsLock = Any()

    private val analysisExecutor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "mcfpp-analysis").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    private val projectIndexExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "mcfpp-project-index").apply { isDaemon = true }
    }

    private val editorExecutor = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "mcfpp-editor").apply { isDaemon = true }
    }

    private val parserExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mcfpp-parser").apply { isDaemon = true }
    }

    private val highlightingExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mcfpp-highlighting").apply { isDaemon = true }
    }

    private val pendingDocumentAnalyses = ConcurrentHashMap<String, ScheduledFuture<*>>()

    private var pendingProjectRefresh: ScheduledFuture<*>? = null
    private var projectRefreshGeneration = 0L

    private var pendingDependentDiagnosticsRefresh: ScheduledFuture<*>? = null

    @Volatile
    private var workspaceRootUris: List<String> = emptyList()

    @Volatile
    private var workspaceIndexReady = true

    private var indexedCompiler: MCFPPCompilerArchive? = null

    init {
        if (MCFPPCompilerArchive.configured()) {
            projectIndexExecutor.scheduleWithFixedDelay({
                if (MCFPPValueMembers.refresh() != indexedCompiler) {
                    scheduleProjectIndexRefresh(0)
                }
            }, 1, 1, TimeUnit.SECONDS)
        }
    }

    fun didOpen(params: DidOpenTextDocumentParams) {
        val document = params.textDocument
        synchronized(projectRefreshLock) {
            val needsProjectRefresh = document.uri.startsWith("file:/") && !projectIndex.hasUsableWorkspaceRoots &&
                projectIndex.sourceProject(document.uri) == null
            synchronized(documents) {
                val snapshot = OpenDocument(document.text, document.version)
                documents[document.uri] = snapshot
                if (!needsProjectRefresh) scheduleDocumentAnalysis(document.uri, snapshot, 0)
            }
            if (needsProjectRefresh) {
                workspaceIndexReady = false
                scheduleProjectIndexRefresh(0)
            }
        }
    }

    fun didChange(params: DidChangeTextDocumentParams) {
        val uri = params.textDocument.uri
        val version = params.textDocument.version
        synchronized(documents) {
            val previous = documents[uri] ?: return
            if (version <= previous.version) return
            val snapshot = OpenDocument(MCFPPTextChanges.apply(previous.text, params.contentChanges), version)
            documents[uri] = snapshot
            scheduleDocumentAnalysis(uri, snapshot, DOCUMENT_CHANGE_DEBOUNCE_MS)
        }
    }

    fun didClose(params: DidCloseTextDocumentParams) {
        val uri = params.textDocument.uri
        synchronized(documents) {
            documents.remove(uri)
            analyses.remove(uri)
            pendingDocumentAnalyses.remove(uri)?.cancel(false)
            workspace.invalidateWorkspaceSymbolCache()
        }
        scheduleProjectIndexRefresh(0)
        server.getClientOrNull()?.publishDiagnostics(PublishDiagnosticsParams(uri, emptyList()))
    }

    fun didSave(params: DidSaveTextDocumentParams) {
        val uri = params.textDocument.uri
        val savedText = params.text ?: return
        synchronized(documents) {
            val previous = documents[uri] ?: return
            if (previous.text != savedText) {
                val snapshot = OpenDocument(savedText, previous.version)
                documents[uri] = snapshot
                scheduleDocumentAnalysis(uri, snapshot, 0)
            }
        }
        if (server.sourceInspections) scheduleDependentDiagnosticsRefresh(uri)
    }

    fun formatting(params: DocumentFormattingParams): CompletableFuture<List<TextEdit>> {
        val text = documents[params.textDocument.uri]?.text
            ?: return CompletableFuture.completedFuture(emptyList())
        return CompletableFuture.supplyAsync({ MCFPPFormatter.format(text, params.options) }, editorExecutor)
    }

    fun rangeFormatting(params: DocumentRangeFormattingParams): CompletableFuture<List<TextEdit>> {
        val text = documents[params.textDocument.uri]?.text
            ?: return CompletableFuture.completedFuture(emptyList())
        return CompletableFuture.supplyAsync({ MCFPPFormatter.format(text, params.options, params.range) }, editorExecutor)
    }

    fun workspaceSymbolsAsync(query: String): CompletableFuture<List<MCFPPSymbol>> =
        onEditor { workspace.workspaceSymbols(query) }

    fun <T> onEditor(action: () -> T): CompletableFuture<T> =
        CompletableFuture.supplyAsync(action, editorExecutor)

    fun setWorkspaceRoots(rootUris: List<String>) {
        workspaceRootUris = rootUris.distinct()
        projectIndex.setWorkspaceRoots(workspaceRootUris)
        workspaceIndexReady = false
        scheduleProjectIndexRefresh(0)
    }

    fun updateWorkspaceRoots(addedUris: List<String>, removedUris: List<String>) {
        val removed = removedUris.toSet()
        setWorkspaceRoots((workspaceRootUris.filterNot { it in removed } + addedUris).distinct())
    }

    fun refreshProjectIndex() {
        scheduleProjectIndexRefresh(PROJECT_CHANGE_DEBOUNCE_MS)
    }

    fun refreshProjectIndex(changedUris: List<String>) {
        if (changedUris.none(projectIndex::isRelevantWorkspaceChange)) {
            return
        }
        refreshProjectIndex()
    }

    fun updateMniSymbols(snapshot: MniSymbolSnapshot) {
        projectIndex.setMniSymbols(snapshot)
        workspace.invalidateWorkspaceSymbolCache()
        scheduleDependentDiagnosticsRefresh()
    }

    fun shutdown() {
        pendingDocumentAnalyses.values.forEach { it.cancel(false) }
        synchronized(projectRefreshLock) {
            pendingProjectRefresh?.cancel(false)
            pendingProjectRefresh = null
        }
        synchronized(dependentDiagnosticsLock) {
            pendingDependentDiagnosticsRefresh?.cancel(false)
            pendingDependentDiagnosticsRefresh = null
        }
        analysisExecutor.shutdownNow()
        projectIndexExecutor.shutdownNow()
        editorExecutor.shutdownNow()
        parserExecutor.shutdownNow()
        highlightingExecutor.shutdownNow()
    }

    fun <T> withEditorAnalysis(
        uri: String, missing: T?, highlighting: Boolean = false,
        render: (MCFPPDocumentAnalysis) -> T?
    ): CompletableFuture<T> {
        val document = documents[uri] ?: return CompletableFuture.completedFuture(missing)
        val parsed = parseDocument(uri, document)
        return parsed.thenApplyAsync({ analysis ->
            requireCurrent(uri, document, analysis)
            val result = render(analysis)
            requireCurrent(uri, document, analysis)
            result
        }, if (highlighting) highlightingExecutor else editorExecutor)
    }

    fun completion(params: CompletionParams, handler: MCFPPCompletionHandler): CompletableFuture<Either<List<CompletionItem>, CompletionList>> {
        val uri = params.textDocument.uri
        val document = documents[uri] ?: return CompletableFuture.completedFuture(Either.forLeft(emptyList()))
        val scope = completionScope(uri, document, params)
        return scope.thenCompose { fragment ->
            requireCurrent(uri, document)
            if (fragment != null) CompletableFuture.completedFuture(fragment) else parseDocument(uri, document)
        }.thenApplyAsync({ analysis ->
            requireCurrent(uri, document)
            handler.completion(params, analysis).also { requireCurrent(uri, document) }
        }, editorExecutor)
    }

    private fun completionScope(uri: String, document: OpenDocument, params: CompletionParams): CompletableFuture<MCFPPDocumentAnalysis?> {
        val previous = analyses[uri] ?: return CompletableFuture.completedFuture(null)
        if (previous.targetVersion != projectIndex.targetVersionForUri(uri)) return CompletableFuture.completedFuture(null)
        val current = document.normalizedText
        if (previous.text == current) return CompletableFuture.completedFuture(previous)
        val edit = MCFPPFunctionEdit.find(previous, current, params.position) ?: return CompletableFuture.completedFuture(null)
        return synchronized(documents) {
            document.completionScope ?: CompletableFuture.supplyAsync({
                requireCurrent(uri, document)
                edit.analyze(previous, current) { requireCurrent(uri, document) }
            }, editorExecutor).also { document.completionScope = it }
        }
    }

    private fun requireCurrent(uri: String, document: OpenDocument, analysis: MCFPPDocumentAnalysis? = null) {
        if (documents[uri] !== document || analysis != null && analyses[uri] !== analysis) {
            throw ResponseErrorException(ResponseError(ResponseErrorCode.ContentModified, "Document changed during analysis", null))
        }
    }

    private fun parseDocument(uri: String, document: OpenDocument): CompletableFuture<MCFPPDocumentAnalysis> =
        synchronized(documents) {
            val version = projectIndex.targetVersionForUri(uri)
            document.parsed?.takeIf { document.targetVersion == version }?.let { return@synchronized it }
            document.targetVersion = version
            CompletableFuture.supplyAsync({
                requireCurrent(uri, document)
                MCFPPDocumentIndex.analyze(uri, document.normalizedText, version) { requireCurrent(uri, document) }
            }, parserExecutor).thenCompose { analysis ->
                val surfaceChanged = synchronized(documents) {
                    requireCurrent(uri, document)
                    if (document.targetVersion != version) {
                        // An index refresh changed the target for this same document snapshot.
                        return@thenCompose parseDocument(uri, document)
                    }
                    val previous = analyses.put(uri, analysis)
                    val surfaceChanged = previous == null || semanticSurface(previous) != semanticSurface(analysis)
                    val rangesChanged = !surfaceChanged && symbolRanges(previous) != symbolRanges(analysis)
                    if (surfaceChanged || rangesChanged) workspace.invalidateWorkspaceSymbolCache()
                    else workspace.evictDocumentSymbolCache(uri)
                    surfaceChanged
                }
                if (surfaceChanged) scheduleDependentDiagnosticsRefresh(uri)
                CompletableFuture.completedFuture(analysis)
            }.also { document.parsed = it }
        }

    private fun scheduleDocumentAnalysis(uri: String, document: OpenDocument, delayMillis: Long) {
        val task = analysisExecutor.schedule({
            if (documents[uri] !== document || !workspaceIndexReady) return@schedule
            parseDocument(uri, document).thenAcceptAsync({ analysis ->
                publishDiagnostics(uri, document, analysis)
            }, analysisExecutor).exceptionally { error ->
                val cause = (error as? CompletionException)?.cause ?: error
                if (cause !is ResponseErrorException || cause.responseError.code != ResponseErrorCode.ContentModified.value) {
                    reportBackgroundFailure("analyzing $uri", cause as? Exception ?: RuntimeException(cause))
                }
                null
            }
        }, delayMillis, TimeUnit.MILLISECONDS)
        pendingDocumentAnalyses.put(uri, task)?.cancel(false)
    }

    private fun publishDiagnostics(uri: String, document: OpenDocument, analysis: MCFPPDocumentAnalysis) {
        if (!workspaceIndexReady || documents[uri] !== document || analyses[uri] !== analysis) return
        val diagnostics = try {
            diagnosticsAndTokens.collectDiagnostics(analysis) { requireCurrent(uri, document, analysis) }
        } catch (error: ResponseErrorException) {
            if (error.responseError.code != ResponseErrorCode.ContentModified.value) throw error
            return
        }
        if (workspaceIndexReady && documents[uri] === document && analyses[uri] === analysis) {
            server.getClientOrNull()?.publishDiagnostics(PublishDiagnosticsParams(uri, diagnostics, document.version))
        }
    }

    private fun scheduleDependentDiagnosticsRefresh(changedUri: String? = null) {
        synchronized(dependentDiagnosticsLock) {
            pendingDependentDiagnosticsRefresh?.cancel(false)
            pendingDependentDiagnosticsRefresh = analysisExecutor.schedule({
                try {
                    invalidateSemanticTokens()
                    documents.forEach { (uri, document) ->
                        val analysis = analyses[uri]
                        if (uri != changedUri && analysis != null && analysis.text == document.normalizedText) {
                            publishDiagnostics(uri, document, analysis)
                        }
                    }
                } catch (error: Exception) {
                    reportBackgroundFailure("refreshing dependent diagnostics", error)
                }
            }, DEPENDENT_DIAGNOSTICS_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun semanticSurface(analysis: MCFPPDocumentAnalysis): String {
        return buildList {
            add("namespace=${analysis.namespaceName.orEmpty()}")
            analysis.imports
                .map { imported -> "import=${imported.namespace}:${imported.importedName}|${imported.alias.orEmpty()}|${imported.source.orEmpty()}" }
                .sorted()
                .forEach(::add)
            (analysis.topLevelSymbols + analysis.typeMembers.values.flatten())
                .map { symbol ->
                    listOf(
                        symbol.name,
                        symbol.kind.name,
                        symbol.namespaceName.orEmpty(),
                        symbol.containerName.orEmpty(),
                        symbol.receiverType.orEmpty(),
                        symbol.typeName.orEmpty(),
                        symbol.enumDataType.orEmpty(),
                        symbol.typePredicate.toString(),
                        symbol.predicateComparison.toString(),
                        symbol.accessModifier.name,
                        symbol.isMacro.toString(),
                        symbol.isNative.toString(),
                        symbol.isAddressable.toString(),
                        symbol.isFinal.toString(),
                        symbol.isReadOnly.toString(),
                        symbol.initializer.takeIf { symbol.kind == org.eclipse.lsp4j.SymbolKind.Field && symbol.typeName == null }.orEmpty(),
                        symbol.superTypes.joinToString(","),
                        parameterSignatureKey(symbol),
                        symbol.contextParameters.joinToString(",") { "${it.name}:${it.typeName}" },
                        symbol.parameters.joinToString(",") { it.resourceKind.orEmpty() }
                    ).joinToString("|")
                }
                .sorted()
                .forEach(::add)
        }.joinToString("\n")
    }

    private fun symbolRanges(analysis: MCFPPDocumentAnalysis): List<Range> =
        (analysis.topLevelSymbols + analysis.typeMembers.values.flatten())
            .map { it.range }

    private fun scheduleProjectIndexRefresh(delayMillis: Long) {
        synchronized(projectRefreshLock) {
            pendingProjectRefresh?.cancel(false)
            val generation = ++projectRefreshGeneration
            pendingProjectRefresh = projectIndexExecutor.schedule({
                try {
                    val compiler = MCFPPValueMembers.refresh()
                    if (compiler != indexedCompiler) {
                        workspaceIndexReady = false
                        indexedCompiler = compiler
                        MCFPPEntitySchemaSources.invalidate()
                        runCatching { top.mcfpp.language.AnnotationCatalog.reloadBuiltins() }
                            .onFailure { reportBackgroundFailure("reloading compiler annotations", Exception(it)) }
                        synchronized(documents) {
                            documents.replaceAll { _, document -> OpenDocument(document.text, document.version) }
                            analyses.clear()
                        }
                    }
                    projectIndex.refresh(documents.mapValues { it.value.text })
                    val openDocuments = synchronized(documents) {
                        workspace.invalidateWorkspaceSymbolCache()
                        documents.toMap()
                    }
                    // Open files are omitted from the disk index. Load their declarations
                    // before sending diagnostics that may depend on imports between them.
                    val pending = openDocuments.map { (uri, document) ->
                        parseDocument(uri, document).handle { _, _ -> Unit }
                    }
                    CompletableFuture.allOf(*pending.toTypedArray()).join()
                } catch (error: Exception) {
                    reportBackgroundFailure("refreshing the project index", error)
                } finally {
                    synchronized(projectRefreshLock) {
                        if (projectRefreshGeneration == generation) {
                            workspaceIndexReady = true
                            synchronized(documents) {
                                documents.forEach { (uri, document) -> scheduleDocumentAnalysis(uri, document, 0) }
                            }
                            invalidateSemanticTokens()
                        }
                    }
                }
            }, delayMillis, TimeUnit.MILLISECONDS)
        }
    }

    private fun reportBackgroundFailure(operation: String, error: Exception) {
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        runCatching {
            server.getClientOrNull()?.logMessage(
                MessageParams(MessageType.Error, "MCFPP language server failed while $operation: $detail")
            )
        }
    }

    private fun invalidateSemanticTokens() {
        runCatching { server.getClientOrNull()?.refreshSemanticTokens() }
            .onSuccess { refresh ->
                refresh?.exceptionally { error ->
                    reportBackgroundFailure("requesting a semantic token refresh", error as? Exception ?: Exception(error))
                    null
                }
            }
            .onFailure { error ->
                reportBackgroundFailure("requesting a semantic token refresh", error as? Exception ?: Exception(error))
            }
    }

    private companion object {
        const val DOCUMENT_CHANGE_DEBOUNCE_MS = 120L
        const val PROJECT_CHANGE_DEBOUNCE_MS = 150L
        const val DEPENDENT_DIAGNOSTICS_DEBOUNCE_MS = 150L
    }
}
