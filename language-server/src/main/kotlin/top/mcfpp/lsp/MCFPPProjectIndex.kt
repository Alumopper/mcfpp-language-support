package top.mcfpp.lsp

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.eclipse.lsp4j.SymbolKind
import top.mcfpp.language.VersionPreprocessor
import top.mcfpp.language.ProjectConfiguration
import top.mcfpp.language.AnnotationCatalog
import top.mcfpp.language.CompilerEditorResources
import java.net.URI
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

data class MCFPPProjectConfig(
    val configFile: Path?,
    val root: Path,
    val sourcePath: Path,
    val rootNamespace: String,
    val includes: List<Path>,
    val jars: List<Path>,
    val targetPath: Path?,
    val ignoreStdLib: Boolean,
    val targetVersion: String = VersionPreprocessor.DEFAULT_VERSION,
    val nativeArtifacts: List<Path> = emptyList(),
    val dataPath: Path = root.resolve("src/main/resources/data"),
    val assetsPath: Path = root.resolve("src/main/resources/assets"),
    val entrypoints: Map<String, String> = emptyMap(),
    val annotations: List<AnnotationCatalog.Entry> = emptyList(),
    val packs: List<top.mcfpp.api.resources.VanillaPacks.Dependency> = emptyList(),
    val implicitNamespaces: List<String> = ProjectConfiguration.DEFAULT_IMPLICIT_NAMESPACES,
)

data class MCFPPProjectSnapshot(
    val fileAnalyses: Map<String, MCFPPDocumentAnalysis> = emptyMap(),
    val librarySymbols: List<MCFPPSymbol> = emptyList(),
    val configFiles: List<String> = emptyList()
)

private data class CachedWorkspaceAnalysis(
    val modifiedAtMillis: Long,
    val size: Long,
    val projectNamespace: String,
    val targetVersion: String,
    val analysis: MCFPPDocumentAnalysis
)

private data class CachedProjectLibraries(
    val signature: String,
    val symbols: List<MCFPPSymbol>
)

private data class LibraryParameterKey(val readOnly: Boolean, val typeName: String, val hasDefault: Boolean)

private data class LibrarySymbolKey(
    val name: String,
    val kind: SymbolKind,
    val namespaceName: String?,
    val containerName: String?,
    val receiverType: String?,
    val typeParameters: List<String>,
    val parameters: List<LibraryParameterKey>
)

class MCFPPProjectIndex {
    private data class MniSymbols(val generation: Long, val symbols: List<MCFPPSymbol>)

    private val symbolPublicationLock = Any()
    private val mniSnapshots = linkedMapOf<String, MniSymbols>()
    private var diskLibrarySymbols = emptyList<MCFPPSymbol>()

    fun setMniSymbols(value: top.mcfpp.language.MniSymbolSnapshot) {
        val project = value.projectUri
        if (project.isNullOrBlank()) return
        synchronized(symbolPublicationLock) {
            val previous = mniSnapshots[project]
            if (previous != null && previous.generation > value.generation) return
            mniSnapshots[project] = MniSymbols(value.generation, value.toSymbols())
            snapshot = snapshot.copy(librarySymbols = mergedLibrarySymbols())
        }
    }
    @Volatile
    private var workspaceRoots: List<Path> = emptyList()

    @Volatile
    internal var hasUsableWorkspaceRoots = false
        private set

    @Volatile
    private var snapshot: MCFPPProjectSnapshot = MCFPPProjectSnapshot()

    @Volatile
    private var resourceIndexes = emptyMap<MCFPPProjectConfig, MCFPPResourceIndex>()

    private var workspaceFileCache: Map<Path, CachedWorkspaceAnalysis> = emptyMap()
    private var indexedCompiler: MCFPPCompilerArchive? = null
    @Volatile private var projectLibraryCache: Map<Path, CachedProjectLibraries> = emptyMap()

    fun setWorkspaceRoots(rootUris: List<String>) {
        workspaceRoots = rootUris.mapNotNull(::uriToPath).distinct()
    }

    @Synchronized
    fun refresh(openDocuments: Map<String, String>): MCFPPProjectSnapshot {
        val compiler = MCFPPValueMembers.archive
        if (compiler != indexedCompiler) {
            indexedCompiler = compiler
            workspaceFileCache = emptyMap()
            projectLibraryCache = emptyMap()
        }
        val roots = workspaceRoots.filter { it.isDirectory() }
        hasUsableWorkspaceRoots = roots.isNotEmpty()
        val projects = if (hasUsableWorkspaceRoots) roots.flatMap(::discoverProjects) else openDocuments.keys
            .mapNotNull(::uriToPath).mapNotNull(ProjectConfiguration::find).distinct().map(::parseConfig)
        val fileAnalyses = linkedMapOf<String, MCFPPDocumentAnalysis>()
        val nextFileCache = linkedMapOf<Path, CachedWorkspaceAnalysis>()
        val nextLibraryCache = linkedMapOf<Path, CachedProjectLibraries>()
        val librarySymbols = mutableListOf<MCFPPSymbol>()
        val configFiles = mutableListOf<String>()

        projects.forEach { project ->
            project.configFile?.toUri()?.toString()?.let(configFiles::add)
            collectWorkspaceFiles(project, openDocuments).forEach { file ->
                val uri = file.toUri().toString()
                runCatching {
                    val normalizedFile = file.toAbsolutePath().normalize()
                    val attributes = Files.readAttributes(normalizedFile, BasicFileAttributes::class.java)
                    val projectNamespace = projectNamespace(project, normalizedFile)
                    val cached = workspaceFileCache[normalizedFile] ?: nextFileCache[normalizedFile]
                    val analysis = if (
                        cached != null &&
                        cached.modifiedAtMillis == attributes.lastModifiedTime().toMillis() &&
                        cached.size == attributes.size() &&
                        cached.projectNamespace == projectNamespace &&
                        cached.targetVersion == project.targetVersion
                    ) {
                        cached.analysis
                    } else {
                        withDefaultNamespace(
                            MCFPPDocumentIndex.analyze(uri, normalizedFile.readText(), project.targetVersion),
                            projectNamespace
                        ).withoutParseTree()
                    }
                    fileAnalyses[uri] = analysis
                    nextFileCache[normalizedFile] = CachedWorkspaceAnalysis(
                        modifiedAtMillis = attributes.lastModifiedTime().toMillis(),
                        size = attributes.size(),
                        projectNamespace = projectNamespace,
                        targetVersion = project.targetVersion,
                        analysis = analysis
                    )
                }
            }
            val libraryCacheKey = (project.configFile ?: project.root).toAbsolutePath().normalize()
            val librarySignature = librarySignature(project)
            val cachedLibraries = projectLibraryCache[libraryCacheKey]
            val projectLibrarySymbols = if (cachedLibraries?.signature == librarySignature) {
                cachedLibraries.symbols
            } else {
                runCatching { loadLibrarySymbols(project) }
                    .onFailure { System.err.println("MCFPP library index: ${it.stackTraceToString()}") }
                    .getOrDefault(emptyList())
            }
            librarySymbols += projectLibrarySymbols
            nextLibraryCache[libraryCacheKey] = CachedProjectLibraries(librarySignature, projectLibrarySymbols)
        }

        workspaceFileCache = nextFileCache
        projectLibraryCache = nextLibraryCache
        resourceIndexes = projects.associateWith(MCFPPResourceIndex::scan)
        return synchronized(symbolPublicationLock) {
            diskLibrarySymbols = librarySymbols
            MCFPPProjectSnapshot(fileAnalyses, mergedLibrarySymbols(), configFiles.distinct()).also { snapshot = it }
        }
    }

    private fun mergedLibrarySymbols(): List<MCFPPSymbol> {
        fun key(symbol: MCFPPSymbol) =
            LibrarySymbolKey(
                symbol.name, symbol.kind, symbol.namespaceName, symbol.containerName, symbol.receiverType, symbol.typeParameters,
                symbol.parameters.map { LibraryParameterKey(it.isReadOnly, it.typeName.filterNot(Char::isWhitespace), it.hasDefault) }
            )
        val live = mniSnapshots.values.flatMap { it.symbols }.associateBy(::key)
        val merged = diskLibrarySymbols.associateBy(::key).toMutableMap()
        for ((identity, source) in live) {
            val library = merged[identity]
            merged[identity] = if (library == null) source else source.copy(
                documentation = source.documentation?.takeUnless(String::isBlank) ?: library.documentation,
                nativeImplementation = source.nativeImplementation ?: library.nativeImplementation,
                parameters = if (source.parameters.size == library.parameters.size) source.parameters.zip(library.parameters)
                    .map { (actual, compiled) -> actual.copy(macroMode = actual.macroMode ?: compiled.macroMode,
                        macroCallbackParameters = actual.macroCallbackParameters.ifEmpty { compiled.macroCallbackParameters },
                        resourceKind = actual.resourceKind ?: compiled.resourceKind) }
                    else source.parameters,
            )
        }
        return merged.values.toList()
    }

    fun snapshot(): MCFPPProjectSnapshot = snapshot

    internal fun resourcesForUri(uri: String): MCFPPResourceIndex? {
        val path = uriToPath(uri)?.toAbsolutePath()?.normalize() ?: return null
        val indexes = resourceIndexes
        return sourceProject(path, indexes.keys)?.let(indexes::get)
    }

    internal fun sourceProject(uri: String): MCFPPProjectConfig? {
        val path = uriToPath(uri)?.toAbsolutePath()?.normalize() ?: return null
        return sourceProject(path)
    }

    internal fun isBuildOutput(path: Path?): Boolean = path != null && resourceIndexes.keys.any { project ->
        val target = project.targetPath ?: return@any false
        path.startsWith(target) && sourceRoots(project).none { it.startsWith(target) && path.startsWith(it) }
    }

    private fun sourceProject(path: Path, projects: Set<MCFPPProjectConfig> = resourceIndexes.keys): MCFPPProjectConfig? =
        projects.filter { project -> sourceRoots(project).any { path.startsWith(it.toAbsolutePath().normalize()) } }
            .maxByOrNull { it.sourcePath.nameCount }

    fun namespaceForUri(uri: String): String? {
        val path = uriToPath(uri)?.toAbsolutePath()?.normalize() ?: return null
        val project = sourceProject(path) ?: return null
        return projectNamespace(project, path)
    }

    fun targetVersionForUri(uri: String): String {
        return sourceProject(uri)?.targetVersion ?: VersionPreprocessor.DEFAULT_VERSION
    }

    internal fun entitySchemasForUri(uri: String): List<MCFPPSymbol>? {
        val project = sourceProject(uri) ?: return null
        val path = (project.configFile ?: project.root).toAbsolutePath().normalize()
        return projectLibraryCache[path]?.symbols?.filter(MCFPPSymbol::isEntitySchemaSymbol)
    }

    fun isRelevantWorkspaceChange(uri: String): Boolean {
        val path = uriToPath(uri)?.toAbsolutePath()?.normalize() ?: return false
        val indexedProjects = resourceIndexes.keys
        if (indexedProjects.any { path.startsWith(it.dataPath) || path.startsWith(it.assetsPath) }) return true
        if (indexedProjects.any { project -> project.packs.any { path.startsWith(it.path()) } }) return true
        return workspaceRoots.any { workspaceRoot ->
            val root = workspaceRoot.toAbsolutePath().normalize()
            if (!path.startsWith(root)) {
                return@any false
            }
            when (path.extension.lowercase()) {
                "mcfpp", "mclib", "jar", "zip" -> true
                "json", "toml", "lock" -> path.parent == root || path.fileName.toString() in setOf("mcfpp.toml", "mcfpp.json") ||
                    path.startsWith(root.resolve(".mcfpp")) || indexedProjects.any { path.startsWith(it.root.resolve(".mcfpp")) }
                else -> false
            }
        }
    }

    internal fun discoverProjects(root: Path): List<MCFPPProjectConfig> {
        if (!root.isDirectory()) {
            return emptyList()
        }
        if (Files.isRegularFile(root.resolve("mcfpp.toml"))) return listOf(parseConfig(root.resolve("mcfpp.toml")))
        val configFiles = Files.list(root).use { paths ->
            paths.filter { it.isRegularFile() && it.extension.equals("json", ignoreCase = true) }
                .filter { path ->
                    runCatching {
                        val text = path.readText()
                        listOf("namespace", "targetPath", "sourcePath", "compileArgs", "include", "includes", "jar", "jars", "version").any { key ->
                            text.contains("\"$key\"")
                        }
                    }.getOrDefault(false)
                }
                .toList()
        }

        if (configFiles.isEmpty()) {
            val nestedProjects = mutableListOf<MCFPPProjectConfig>()
            val generatedDirectories = setOf(".git", ".idea", ".gradle", ".mcfpp", "build", "out", "target", "node_modules")
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == root) return FileVisitResult.CONTINUE
                    if (dir.name in generatedDirectories) return FileVisitResult.SKIP_SUBTREE
                    val config = dir.resolve("mcfpp.toml")
                    if (Files.isRegularFile(config)) {
                        nestedProjects += parseConfig(config)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            if (nestedProjects.isNotEmpty()) return nestedProjects
            val gradleSource = root.resolve("src/main/mcfpp")
            val sourcePath = if (gradleSource.exists()) gradleSource else root
            return listOf(
                MCFPPProjectConfig(
                    configFile = null,
                    root = root,
                    sourcePath = sourcePath,
                    rootNamespace = root.name,
                    includes = emptyList(),
                    jars = emptyList(),
                    targetPath = null,
                    ignoreStdLib = false
                )
            )
        }

        return configFiles.map(::parseConfig)
    }

    private fun parseConfig(configFile: Path): MCFPPProjectConfig {
        val config = ProjectConfiguration.read(configFile)
        val modelFile = config.root().resolve(".mcfpp/ide-model.json")
        val model = runCatching { JsonParser.parseString(modelFile.readText()).asJsonObject }.getOrNull()
        val libraries = model?.artifactPaths("libraries").orEmpty()
        val nativeArtifacts = model?.artifactPaths("plugins").orEmpty()
        val registered = config.root().resolve(".mcfpp/annotations.json")
        val annotations = runCatching { Files.newBufferedReader(registered).use(AnnotationCatalog::read) }.getOrDefault(emptyList()) +
            runCatching { Files.newBufferedReader(modelFile).use(AnnotationCatalog::readProjectModel) }.getOrDefault(emptyList())
        return MCFPPProjectConfig(configFile, config.root(), config.sourcePath(), config.namespace(),
            config.includes() + libraries, config.jars(), config.targetPath(), config.ignoreStdLib(), config.version(),
            nativeArtifacts, config.dataPath(), config.assetsPath(), config.entrypoints(), annotations,
            packs = config.packs(), implicitNamespaces = config.implicitNamespaces())
    }

    private fun JsonObject.artifactPaths(key: String): List<Path> =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { entry ->
            runCatching { Path.of(entry.asJsonObject.get("path").asString) }.getOrNull()
        }.orEmpty()

    private fun readStringList(element: JsonElement?): List<String> {
        if (element == null || element.isJsonNull) {
            return emptyList()
        }
        if (element.isJsonArray) {
            return element.asJsonArray.mapNotNull { item ->
                item?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
            }
        }
        if (element.isJsonPrimitive) {
            return listOfNotNull(element.asString.takeIf { it.isNotBlank() })
        }
        return emptyList()
    }

    private fun collectWorkspaceFiles(project: MCFPPProjectConfig, openDocuments: Map<String, String>): List<Path> {
        return sourceRoots(project).filter { it.isDirectory() }.flatMap { root ->
            Files.walk(root).use { paths ->
                paths.filter { it.isRegularFile() && it.extension.equals("mcfpp", ignoreCase = true) }
                    .filter { it.toUri().toString() !in openDocuments }
                    .toList()
            }
        }.distinct()
    }

    private fun sourceRoots(project: MCFPPProjectConfig): List<Path> =
        listOf(project.sourcePath, project.root.resolve("src/test/mcfpp")).distinct()

    private fun loadLibrarySymbols(project: MCFPPProjectConfig): List<MCFPPSymbol> {
        return buildList {
            val testApi = this@MCFPPProjectIndex.javaClass.classLoader.getResource("testing/assertions.mcfpp")
            if (testApi != null) {
                val analysis = testApi.openStream().bufferedReader(Charsets.UTF_8).use {
                    MCFPPDocumentIndex.analyze(testApi.toExternalForm(), it.readText(), project.targetVersion).withoutParseTree()
                }
                addAll(analysis.topLevelSymbols.filter { it.kind == SymbolKind.Function }.map { it.copy(isExternal = true) })
            }
            val contextEntries = MCFPPValueMembers.globals()
            addAll(MCFPPContextBuiltins.symbols().filter { symbol -> contextEntries.none { it.name == symbol.name && symbol.topLevel } })
            addAll(contextEntries)
            if (!project.ignoreStdLib) {
                addAll(MCFPPEntityBuiltins.symbols(project.configFile?.toUri()?.toString() ?: project.root.toUri().toString()))
                val stdlibBytes = readStdlibIndexBytes(project.targetVersion)
                if (stdlibBytes != null) {
                    val declarations = librarySymbols(stdlibBytes, project.configFile?.toUri()?.toString() ?: "", true)
                    addAll(MCFPPEntitySchemaSources.withLocations(declarations, project.targetVersion))
                }
            }
            (project.includes + project.jars).distinct().forEach { path ->
                if (!path.exists()) return@forEach
                val files = if (path.isDirectory()) Files.walk(path).use { entries -> entries.filter { it.isRegularFile() && it.extension == "mclib" }.toList() } else listOf(path)
                for (file in files) {
                    val bytes = when (file.extension.lowercase()) {
                        "mclib" -> Files.readAllBytes(file)
                        "jar", "zip" -> ZipFile(file.toFile()).use { zip ->
                            val entry = zip.getEntry("bin.mclib") ?: zip.getEntry("datapack/bin.mclib")
                            entry?.let { zip.getInputStream(it).use { stream -> stream.readBytes() } }
                        }
                        else -> null
                    }
                    if (bytes != null) addAll(librarySymbols(bytes, file.toUri().toString(), false,
                        MCFPPSourceJarResolver(file, project.nativeArtifacts + project.jars, project.root)))
                }
            }
        }
    }

    internal fun projectNamespace(project: MCFPPProjectConfig, file: Path): String {
        val tests = project.root.resolve("src/test/mcfpp").toAbsolutePath().normalize()
        val source = if (file.toAbsolutePath().normalize().startsWith(tests)) tests else project.sourcePath
        return ProjectConfiguration.namespaceFor(source, project.rootNamespace, file)
    }

    private fun withDefaultNamespace(analysis: MCFPPDocumentAnalysis, defaultNamespace: String): MCFPPDocumentAnalysis {
        if (analysis.namespaceName != null) {
            return analysis
        }
        fun MCFPPSymbol.withNamespace(): MCFPPSymbol =
            if (namespaceName == null) copy(namespaceName = defaultNamespace) else this

        val symbols = analysis.symbols.map { it.withNamespace() }
        return analysis.copy(
            namespaceName = defaultNamespace,
            symbols = symbols,
            typeMembers = analysis.typeMembers.mapValues { (_, members) -> members.map { it.withNamespace() } },
            topLevelSymbols = analysis.topLevelSymbols.map { it.withNamespace() },
            declarationsByName = symbols.groupBy { it.name }
        )
    }

    private fun String.toMcfppSnakeCase(): String {
        return buildString(length + 4) {
            this@toMcfppSnakeCase.forEachIndexed { index, char ->
                when {
                    char.isLowerCase() || char.isDigit() || char in "_-." -> append(char)
                    char.isUpperCase() -> {
                        if (index > 0) append('_')
                        append(char.lowercaseChar())
                    }
                    else -> append("u${char.code.toString(16)}")
                }
            }
        }
    }

    private fun librarySignature(project: MCFPPProjectConfig): String {
        return buildList {
            add("compiler=${MCFPPValueMembers.archive}")
            add("stdlib=${!project.ignoreStdLib}")
            if (!project.ignoreStdLib) add("target=${project.targetVersion}")
            (project.includes + project.jars + project.nativeArtifacts)
                .map { it.toAbsolutePath().normalize() }
                .distinct()
                .forEach { path ->
                    add(path.toString())
                    if (path.isDirectory()) {
                        runCatching {
                            Files.walk(path).use { paths ->
                                paths.filter { it.isRegularFile() && it.extension.equals("mclib", ignoreCase = true) }
                                    .sorted()
                                    .forEach {
                                        add(fileFingerprint(it))
                                        add(fileFingerprint(MCFPPSourceJarResolver.adjacentSources(it)))
                                    }
                            }
                        }
                    } else {
                        add(fileFingerprint(path))
                        add(fileFingerprint(MCFPPSourceJarResolver.adjacentSources(path)))
                    }
                }
        }.joinToString("|")
    }

    private fun fileFingerprint(path: Path): String {
        if (!path.isRegularFile()) {
            return "${path.toAbsolutePath().normalize()}:missing"
        }
        return runCatching {
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
            "${path.toAbsolutePath().normalize()}:${attributes.lastModifiedTime().toMillis()}:${attributes.size()}"
        }.getOrElse { "${path.toAbsolutePath().normalize()}:unreadable" }
    }


    private fun readStdlibIndexBytes(targetVersion: String): ByteArray? {
        val resource = CompilerEditorResources.open("datapack/targets/$targetVersion/bin.mclib")
            ?: CompilerEditorResources.open("datapack/bin.mclib")
        return resource?.use { it.readBytes() }
    }

    private fun resolveProjectPath(root: Path, rawPath: String): Path {
        return runCatching {
            val candidate = Paths.get(rawPath)
            if (candidate.isAbsolute) candidate.normalize() else root.resolve(rawPath).normalize()
        }.getOrDefault(root.resolve(rawPath).normalize())
    }

    private fun uriToPath(uri: String): Path? {
        return runCatching {
            when {
                uri.startsWith("file:/") -> Paths.get(URI(uri))
                else -> Paths.get(uri)
            }
        }.getOrNull()
    }
}
