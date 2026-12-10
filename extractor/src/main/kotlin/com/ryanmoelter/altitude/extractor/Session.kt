package com.ryanmoelter.altitude.extractor

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.ryanmoelter.altitude.facts.SkippedPluginFact
import java.io.File
import java.nio.file.Path
import kotlin.io.path.exists
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.standalone.StandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.api.standalone.base.declarations.KotlinStandaloneFirCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.project.structure.builder.KaModuleContainerBuilder
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtLibraryModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSdkModule
import org.jetbrains.kotlin.analysis.project.structure.builder.buildKtSourceModule
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.arguments.parseCommandLineArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.common.setupLanguageVersionSettings
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.plugins.PluginCliParser
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersionSettings
import org.jetbrains.kotlin.config.MessageCollectorAccess
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter
import org.jetbrains.kotlin.platform.TargetPlatform
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.psi.KtFile

class LoadedModule(
  val input: ModuleInput,
  /** One per fragment, or a single module when the input has none. */
  val modules: List<KaSourceModule>,
  /** Sorted by [LoadedFile.source]'s relative path. */
  val files: List<LoadedFile>,
)

class LoadedFile(val source: SourceInput, val psi: KtFile)

/** The SDKs count toward [libraryModules] but not [classpathRoots]. */
data class SessionShape(val sourceModules: Int, val libraryModules: Int, val classpathRoots: Int) {
  override fun toString() =
    "session: $sourceModules source modules, $libraryModules library modules, " +
      "$classpathRoots classpath roots"
}

/** A standalone Analysis API session holding every module of an [AnalysisInput]. */
class AltitudeSession
private constructor(
  private val disposable: Disposable,
  val modules: List<LoadedModule>,
  val shape: SessionShape,
  val skippedPlugins: List<SkippedPlugin>,
) : AutoCloseable {

  override fun close() = Disposer.dispose(disposable)

  companion object {
    fun open(input: AnalysisInput): AltitudeSession {
      val disposable = Disposer.newDisposable("altitude")
      try {
        val ordered = dependenciesFirst(input.modules)
        val built = LinkedHashMap<String, List<KaSourceModule>>()
        val classpaths = classpathRoots(ordered)
        lateinit var libraries: LibraryModules
        lateinit var plugins: Plugins
        val session =
          buildStandaloneAnalysisAPISession(disposable) {
            plugins = plugins(ordered, disposable)
            plugins.configuration?.let { configuration ->
              registerProjectService(
                KotlinCompilerPluginsProvider::class.java,
                KotlinStandaloneFirCompilerPluginsProvider(configuration),
              )
            }
            buildKtModuleProvider {
              platform = JvmPlatforms.defaultJvmPlatform
              libraries = LibraryModules(this)
              for (module in ordered) {
                built[module.name] =
                  sourceModules(module, libraries, classpaths.getValue(module.name), built)
                    .map(::addModule)
              }
            }
          }
        val shape =
          SessionShape(
            sourceModules = built.values.sumOf { it.size },
            libraryModules = libraries.count,
            classpathRoots = classpaths.values.flatten().map { it.path }.distinct().size,
          )
        return AltitudeSession(
          disposable,
          ordered.map { load(it, built.getValue(it.name), session) },
          shape,
          plugins.skipped,
        )
      } catch (e: Throwable) {
        Disposer.dispose(disposable)
        throw e
      }
    }

    private fun KaModuleContainerBuilder.sourceModules(
      input: ModuleInput,
      libraries: LibraryModules,
      classpath: List<LibraryRoot>,
      built: Map<String, List<KaSourceModule>>,
    ): List<KaSourceModule> {
      val targetPlatform = input.targetPlatform()
      val settings = input.languageVersionSettings()
      val fragments = input.fragments.ifEmpty { listOf(FragmentInput(name = "")) }
      val byFragment = LinkedHashMap<String, KaSourceModule>()
      for (fragment in fragments) {
        val isLast = fragment == fragments.last()
        byFragment[fragment.name] = buildKtSourceModule {
          moduleName = listOf(input.name, fragment.name).filter { it.isNotEmpty() }.joinToString("/")
          platform = targetPlatform
          languageVersionSettings = settings
          addSourceRoots(
            input.sources
              .filter {
                input.fragments.isEmpty() ||
                  it.fragment == fragment.name ||
                  (it.fragment == null && isLast)
              }
              .map { it.path }
          )
          addRegularDependency(libraries.sdk(input, targetPlatform))
          for (name in fragment.dependsOn) {
            addDependsOnDependency(
              byFragment[name] ?: error("${input.name}: $name must come before ${fragment.name}")
            )
          }
          for (dependency in input.moduleDependencies) {
            built.getValue(dependency).forEach(::addRegularDependency)
          }
          classpath.forEach { addRegularDependency(libraries.classpath(it)) }
        }
      }
      return byFragment.values.toList()
    }

    private fun load(
      input: ModuleInput,
      modules: List<KaSourceModule>,
      session: StandaloneAnalysisAPISession,
    ): LoadedModule {
      val byPath = input.sources.associateBy { it.path.toAbsolutePath().normalize().toString() }
      val files =
        modules
          .flatMap { session.modulesWithFiles[it].orEmpty() }
          .filterIsInstance<KtFile>()
          .map { psi ->
            val source =
              byPath[Path.of(psi.virtualFile.path).toAbsolutePath().normalize().toString()]
                ?: error("${psi.virtualFile.path} is not a source of ${input.name}")
            LoadedFile(source, psi)
          }
      val expected = input.sources.filter { it.path.toString().endsWith(".kt") }
      val missing =
        expected.map { it.relativePath }.toSet() - files.map { it.source.relativePath }.toSet()
      check(missing.isEmpty() && files.size == expected.size) {
        "${input.name}: the input names ${expected.size} Kotlin files but the session loaded " +
          "${files.size}; missing: ${missing.sorted().take(10)}"
      }
      return LoadedModule(input, modules, files.sortedBy { it.source.relativePath })
    }

    private fun dependenciesFirst(modules: List<ModuleInput>): List<ModuleInput> {
      val byName = modules.associateBy { it.name }
      val ordered = LinkedHashMap<String, ModuleInput>()
      val visiting = HashSet<String>()
      fun visit(module: ModuleInput) {
        if (module.name in ordered) return
        check(visiting.add(module.name)) { "Module dependency cycle at ${module.name}" }
        module.moduleDependencies.sorted().forEach { name ->
          visit(byName[name] ?: error("${module.name} depends on unknown module $name"))
        }
        ordered[module.name] = module
      }
      modules.sortedBy { it.name }.forEach(::visit)
      return ordered.values.toList()
    }
  }
}

/** Builds each distinct SDK and classpath root once, so modules that share one share its module. */
private class LibraryModules(private val container: KaModuleContainerBuilder) {
  private val sdks = HashMap<Any, KaLibraryModule>()
  private val roots = HashMap<LibraryRoot, KaLibraryModule>()

  val count: Int
    get() = sdks.size + roots.size

  fun sdk(input: ModuleInput, targetPlatform: TargetPlatform): KaLibraryModule =
    when (input.platform) {
      Platform.JVM -> {
        val home = input.jdkHome ?: Path.of(System.getProperty("java.home"))
        sdks.getOrPut(targetPlatform to home) {
          container.buildKtSdkModule {
            platform = targetPlatform
            libraryName = "jdk"
            addBinaryRootsFromJdkHome(home, isJre = false)
          }
        }
      }
      Platform.ANDROID ->
        sdks.getOrPut(targetPlatform to input.bootClasspath) {
          container.buildKtLibraryModule {
            platform = targetPlatform
            libraryName = "android-sdk"
            addBinaryRoots(input.bootClasspath.filter { it.exists() })
          }
        }
    }

  fun classpath(root: LibraryRoot): KaLibraryModule =
    roots.getOrPut(root) {
      container.buildKtLibraryModule {
        platform = root.platform
        libraryName = root.path.toString()
        addBinaryRoot(root.path)
      }
    }
}

internal data class LibraryRoot(val platform: TargetPlatform, val path: Path)

/**
 * Each module's existing classpath roots in classpath order, as roots that every JVM and Android
 * module shares. A library session sees only its own roots and the builtins, so a reference from
 * one jar to another resolves in the session of the source module that depends on both, and the
 * first of those dependencies to hold a class wins.
 */
internal fun classpathRoots(
  modules: List<ModuleInput>,
  exists: (Path) -> Boolean = { it.exists() },
): Map<String, List<LibraryRoot>> =
  modules.associate { module ->
    val platform = module.targetPlatform()
    module.name to module.classpath.filter(exists).distinct().map { LibraryRoot(platform, it) }
  }

private fun ModuleInput.targetPlatform(): TargetPlatform =
  JvmPlatforms.jvmPlatformByTargetVersion(
    jvmTarget?.let(JvmTarget::fromString) ?: JvmTarget.DEFAULT
  )

private fun ModuleInput.languageVersionSettings(): LanguageVersionSettings {
  val arguments = K2JVMCompilerArguments()
  parseCommandLineArguments(
    buildList {
      languageVersion?.let { add("-language-version=$it") }
      apiVersion?.let { add("-api-version=$it") }
      if (fragments.isNotEmpty()) add("-Xmulti-platform")
      addAll(compilerArgs)
    },
    arguments,
  )
  return CompilerConfiguration.create()
    .apply { setupLanguageVersionSettings(arguments) }
    .languageVersionSettings
}

/** A compiler plugin jar the session runs without, because it failed to load or register. */
data class SkippedPlugin(val jar: Path, val compilations: Int, val error: Throwable) {
  /** Leaves out the message, which may name a path on this machine. */
  fun toFact() = SkippedPluginFact(jar.fileName.toString(), compilations, error.javaClass.name)

  override fun toString(): String {
    val message = error.message?.lines()?.first()?.let { ": $it" }.orEmpty()
    return "compiler plugin skipped: ${jar.fileName} on $compilations compilations: " +
      "${error.javaClass.name}$message"
  }
}

/** Null when nothing was skipped, so meta.json leaves the key out. */
fun List<SkippedPlugin>.toMeta(): List<SkippedPluginFact>? = map { it.toFact() }.ifEmpty { null }

private class Plugins(val configuration: CompilerConfiguration?, val skipped: List<SkippedPlugin>)

/**
 * The session takes one set of compiler plugins for every module, so this is the union of what the
 * modules name, minus the plugins that fail on their own. The configuration is null when none is
 * left.
 */
private fun plugins(modules: List<ModuleInput>, disposable: Disposable): Plugins {
  val declared = modules.flatMap { it.compilerPluginClasspath }.filter { it.exists() }.distinct()
  val options = modules.flatMap { it.compilerPluginOptions }.distinct()
  val skipped =
    declared.mapNotNull { jar ->
      pluginFailure(bundledPlugin(jar) ?: jar, options, disposable)?.let { error ->
        SkippedPlugin(jar, modules.count { jar in it.compilerPluginClasspath }, error)
      }
    }
  val usable =
    (declared - skipped.map { it.jar }.toSet()).map { bundledPlugin(it) ?: it }.distinct()
  return Plugins(usable.ifEmpty { null }?.let { loadPlugins(it, options, disposable) }, skipped)
}

/**
 * Loads [jar] alone and configures its FIR extensions, which the session would otherwise do only
 * when it first resolves a module.
 */
@OptIn(ExperimentalCompilerApi::class)
private fun pluginFailure(jar: Path, options: List<String>, parent: Disposable): Throwable? {
  val probe = Disposer.newDisposable("compiler plugin probe")
  Disposer.register(parent, probe)
  return try {
    val configuration = loadPlugins(listOf(jar), options, probe)
    val storage = CompilerPluginRegistrar.ExtensionStorage()
    for (registrar in configuration.getList(CompilerPluginRegistrar.COMPILER_PLUGIN_REGISTRARS)) {
      with(registrar) { storage.registerExtensions(configuration) }
    }
    storage[FirExtensionRegistrarAdapter].forEach { (it as FirExtensionRegistrar).configure() }
    null
  } catch (e: VirtualMachineError) {
    throw e
  } catch (e: PluginVmError) {
    throw e
  } catch (e: Throwable) {
    e
  } finally {
    Disposer.dispose(probe)
  }
}

@OptIn(MessageCollectorAccess::class)
private fun loadPlugins(
  jars: List<Path>,
  options: List<String>,
  disposable: Disposable,
): CompilerConfiguration {
  val errors = ErrorCollector()
  return CompilerConfiguration.create().apply {
    put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, errors)
    val exit =
      PluginCliParser.loadPluginsSafe(
        jars.map { it.toString() },
        options,
        emptyList(),
        this,
        disposable,
      )
    if (exit == ExitCode.OK) return@apply
    val summary = "$exit ${errors.messages.joinToString("; ") { it.lines().first() }}"
    if (errors.messages.any(VM_ERROR::containsMatchIn)) throw PluginVmError(summary)
    throw PluginLoadException(summary)
  }
}

/**
 * `loadPluginsSafe` catches every throwable and passes on only its rendered stack trace, so a VM
 * error shows as its class name on the first line or after `Caused by: `.
 */
private val VM_ERROR =
  Regex(
    """(?m)^(Caused by: )?java\.lang\.""" +
      """(OutOfMemoryError|StackOverflowError|InternalError|UnknownError)\b"""
  )

class PluginLoadException(message: String) : Exception(message)

/** A VM error while a plugin loads, which must stop the run rather than skip the plugin. */
class PluginVmError(message: String) : Error(message)

private class ErrorCollector : MessageCollector {
  val messages = mutableListOf<String>()

  override fun clear() = messages.clear()

  override fun hasErrors() = messages.isNotEmpty()

  override fun report(
    severity: CompilerMessageSeverity,
    message: String,
    location: CompilerMessageSourceLocation?,
  ) {
    if (severity.isError) messages += message
  }
}

/** Each relocated plugin jar a build names, with the artifact of its unrelocated build. */
private val RELOCATED_PLUGINS =
  listOf(
    Regex("""(kotlin-.+-compiler-plugin)-embeddable-\d.*\.jar""") to "$1",
    Regex("""kotlin-parcelize-compiler-\d.*\.jar""") to "parcelize-compiler-plugin-for-ide",
  )

/**
 * A build names plugin jars that refer to IntelliJ classes under the package
 * kotlin-compiler-embeddable relocates them to. This session runs the unrelocated compiler, so it
 * swaps in the unrelocated jar of the same plugin from its own classpath.
 */
private fun bundledPlugin(jar: Path): Path? {
  val name = jar.fileName.toString()
  val (pattern, replacement) =
    RELOCATED_PLUGINS.firstOrNull { it.first.matches(name) } ?: return null
  val bundled = Regex(Regex.escape(pattern.replace(name, replacement)) + """-\d.*\.jar""")
  return System.getProperty("java.class.path")
    .split(File.pathSeparator)
    .map(Path::of)
    .firstOrNull { bundled.matches(it.fileName.toString()) }
}
