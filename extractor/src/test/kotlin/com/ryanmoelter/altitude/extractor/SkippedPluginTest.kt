package com.ryanmoelter.altitude.extractor

import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.io.path.outputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

/**
 * A plugin jar that fails to load or to register is reported once and left out. Its compilations
 * resolve without it, and Parcelize, which loads, still generates `Point.writeToParcel`.
 */
class SkippedPluginTest {
  private val dir = createTempDirectory("altitude-plugins")

  @Test
  fun aPluginThatFailsToLoadIsSkipped() {
    val skipped = skippedWith(pluginJar("missing-registrar.jar", "fixture.MissingRegistrar"))
    assertEquals<Class<*>>(PluginLoadException::class.java, skipped.error.javaClass)
    assertEquals(
      "compiler plugin skipped: missing-registrar.jar on 2 compilations: " +
        "${PluginLoadException::class.java.name}: INTERNAL_ERROR " +
        "java.lang.ClassNotFoundException: fixture.MissingRegistrar",
      skipped.toString(),
    )
  }

  @Test
  fun aPluginThatFailsToRegisterIsSkipped() {
    val skipped = skippedWith(pluginJar("failing-registrar.jar", FailingRegistrar::class.java.name))
    assertEquals<Class<*>>(NoClassDefFoundError::class.java, skipped.error.javaClass)
    assertEquals(
      "compiler plugin skipped: failing-registrar.jar on 2 compilations: " +
        "java.lang.NoClassDefFoundError: relocated/PsiElement",
      skipped.toString(),
    )
    assertEquals("failing-registrar.jar", skipped.toFact().jar)
  }

  private fun skippedWith(jar: Path): SkippedPlugin {
    val plugins = listOf(jar, ParcelizePluginTest.relocatedParcelize)
    val parcelize = Fixture.module("parcelize").copy(compilerPluginClasspath = plugins)
    val other = Fixture.module("serialization").copy(compilerPluginClasspath = listOf(jar))
    return AltitudeSession.open(AnalysisInput(listOf(parcelize, other))).use { session ->
      val sites = collectCallSites(session)
      assertEquals(
        "fixture/parcelize/Point.writeToParcel",
        sites.single { it.site == Site.CALL && it.text == "writeToParcel" }.symbol,
      )
      val skipped = session.skippedPlugins.single()
      val report = ResolveReport(sites, session.skippedPlugins).text()
      assertTrue("== compiler plugins skipped ==\n$skipped\n" in report, report)
      skipped
    }
  }

  /**
   * A jar holding only the registrar service, so the plugin class loader takes the class from the
   * test class path.
   */
  private fun pluginJar(name: String, registrar: String): Path {
    val jar = dir.resolve(name)
    JarOutputStream(jar.outputStream()).use {
      it.putNextEntry(
        JarEntry("META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar")
      )
      it.write("$registrar\n".toByteArray())
      it.closeEntry()
    }
    return jar
  }
}

/** Fails the way a plugin built for the relocated compiler does when its FIR extensions configure. */
@OptIn(ExperimentalCompilerApi::class)
class FailingRegistrar : CompilerPluginRegistrar() {
  override val pluginId = "fixture.failing"
  override val supportsK2 = true

  override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
    FirExtensionRegistrarAdapter.registerExtension(
      object : FirExtensionRegistrar() {
        override fun ExtensionRegistrarContext.configurePlugin() {
          throw NoClassDefFoundError("relocated/PsiElement")
        }
      }
    )
  }
}
