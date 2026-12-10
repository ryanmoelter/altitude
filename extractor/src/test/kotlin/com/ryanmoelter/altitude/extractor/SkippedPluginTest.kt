package com.ryanmoelter.altitude.extractor

import com.ryanmoelter.altitude.facts.FactStore
import com.ryanmoelter.altitude.facts.Facts
import com.ryanmoelter.altitude.facts.MetaFact
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter

/**
 * A plugin jar that fails to load or to register is reported once and left out. Its compilations
 * resolve without it, and Parcelize, which loads, still generates `Point.writeToParcel`. A VM error
 * while a plugin loads stops the run instead.
 */
class SkippedPluginTest {
  private val dir = createTempDirectory("altitude-plugins")

  @OptIn(ExperimentalPathApi::class)
  @AfterTest
  fun deleteDir() = dir.deleteRecursively()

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
  }

  @Test
  fun aVmErrorWhileAPluginLoadsStopsTheRun() {
    val jar = pluginJar("overflowing-registrar.jar", OverflowingRegistrar::class.java.name)
    val module = Fixture.module("serialization").copy(compilerPluginClasspath = listOf(jar))
    assertFailsWith<PluginVmError> { AltitudeSession.open(AnalysisInput(listOf(module))) }
  }

  @Test
  fun aMissingMessageIsLeftOut() {
    assertEquals(
      "compiler plugin skipped: x.jar on 1 compilations: java.lang.IllegalStateException",
      SkippedPlugin(Path.of("/a/x.jar"), 1, IllegalStateException()).toString(),
    )
  }

  @Test
  fun metaRecordsTheJarCountAndErrorClassOnly() {
    val skipped = skippedWith(pluginJar("failing-registrar.jar", FailingRegistrar::class.java.name))
    assertEquals(
      """[{"jar":"failing-registrar.jar","compilations":2,""" +
        """"errorClass":"java.lang.NoClassDefFoundError"}]""",
      writtenMeta(listOf(skipped))["skippedCompilerPlugins"].toString(),
    )
  }

  @Test
  fun metaHasNoSkippedKeyWhenEveryPluginLoads() {
    assertFalse("skippedCompilerPlugins" in writtenMeta(emptyList()))
  }

  private fun writtenMeta(skipped: List<SkippedPlugin>): JsonObject {
    val out = dir.resolve("facts")
    FactStore.write(out, Facts(), MetaFact(skippedCompilerPlugins = skipped.toMeta()))
    return Json.parseToJsonElement(out.resolve("meta.json").readText()).jsonObject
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

/** Fails like a plugin built for the relocated compiler, while configuring its FIR extensions. */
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

@OptIn(ExperimentalCompilerApi::class)
class OverflowingRegistrar : CompilerPluginRegistrar() {
  init {
    throw StackOverflowError()
  }

  override val pluginId = "fixture.overflowing"
  override val supportsK2 = true

  override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) = Unit
}
