package com.ryanmoelter.altitude.extractor

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.jetbrains.kotlin.platform.js.JsPlatforms
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms

class ClasspathRootsTest {
  private val core = Path.of("/libs/core.jar")
  private val json = Path.of("/libs/json.jar")
  private val http = Path.of("/libs/http.jar")
  private val missing = Path.of("/libs/missing.jar")

  private fun module(
    name: String,
    vararg classpath: Path,
    jvmTarget: String = "17",
    platform: Platform = Platform.JVM,
  ) =
    ModuleInput(
      name,
      sources = emptyList(),
      classpath = classpath.toList(),
      platform = platform,
      jvmTarget = jvmTarget,
    )

  private fun roots(vararg modules: ModuleInput) =
    classpathRoots(modules.toList(), exists = { it != missing })

  @Test
  fun modulesOfOnePlatformShareRootsAndKeepClasspathOrder() {
    val roots =
      roots(
        module(":a", core, json),
        module(":b", json, core, http),
        module(":c", http, core, platform = Platform.ANDROID),
      )

    assertEquals(listOf(core, json), roots.getValue(":a").map { it.path })
    assertEquals(listOf(json, core, http), roots.getValue(":b").map { it.path })
    assertEquals(listOf(http, core), roots.getValue(":c").map { it.path })
    assertEquals(3, roots.values.flatten().toSet().size)
  }

  @Test
  fun jvmTargetsShareBecauseTargetPlatformEqualityIgnoresThem() {
    val roots = roots(module(":a", core), module(":b", core, jvmTarget = "1.8"))

    assertEquals(roots.getValue(":a").single(), roots.getValue(":b").single())
  }

  @Test
  fun distinctTargetPlatformsDoNotShare() {
    assertNotEquals(
      LibraryRoot(JvmPlatforms.defaultJvmPlatform, core),
      LibraryRoot(JsPlatforms.defaultJsPlatform, core),
    )
  }

  @Test
  fun dropsMissingAndRepeatedEntries() {
    val roots = roots(module(":a", missing, core, json, core))

    assertEquals(listOf(core, json), roots.getValue(":a").map { it.path })
  }
}
