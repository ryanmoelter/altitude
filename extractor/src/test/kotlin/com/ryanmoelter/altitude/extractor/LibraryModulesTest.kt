package com.ryanmoelter.altitude.extractor

import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import javax.tools.ToolProvider
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.symbols.findClass
import org.jetbrains.kotlin.name.ClassId

/**
 * Each classpath root is its own library module. Classpath order still decides between jars that
 * hold the same class, and a class in one jar still sees the supertypes and annotations of another.
 */
@OptIn(ExperimentalPathApi::class)
class LibraryModulesTest {
  private val temp = createTempDirectory("library-modules")

  @AfterTest fun deleteTemp() = temp.deleteRecursively()

  @Test
  fun classpathOrderDecidesBetweenJarsThatHoldTheSameClass() {
    val first = jar("first", "lib/Greeter.java" to greeter("first"))
    val second = jar("second", "lib/Greeter.java" to greeter("second"))
    val source =
      source(
        "Greet.kt",
        "import lib.Greeter\nfun greet() { Greeter().first(); Greeter().second() }",
      )

    fun resolvedCalls(vararg classpath: Path) =
      sites(module(":app", source, *classpath))
        .filter { it.site == Site.CALL && it.target.resolved }
        .map { it.text }

    assertEquals(listOf("Greeter", "first", "Greeter"), resolvedCalls(first, second))
    assertEquals(listOf("Greeter", "Greeter", "second"), resolvedCalls(second, first))
  }

  @Test
  fun aClassSeesTheSupertypeAndAnnotationOfAnotherJar() {
    val base =
      jar(
        "base",
        "base/Base.java" to
          "package base; public class Base<T> { public T inherited() { return null; } }",
        "base/Marker.java" to
          "package base; import java.lang.annotation.*; " +
            "@Retention(RetentionPolicy.RUNTIME) public @interface Marker {}",
      )
    val derived =
      jar(
        "derived",
        "derived/Derived.java" to
          "package derived; @base.Marker public class Derived extends base.Base {}",
        classpath = base,
      )
    val source = source("Call.kt", "import derived.Derived\nfun call(d: Derived) { d.inherited() }")
    val input = AnalysisInput(listOf(module(":app", source, derived, base)))

    val sites = sites(input.modules.single())
    assertEquals(emptyList(), sites.filterNot { it.target.resolved })
    assertEquals("derived/Derived.inherited", sites.single { it.text == "inherited" }.symbol)

    AltitudeSession.open(input).use { session ->
      analyze(session.modules.single().files.single().psi) {
        val annotation =
          assertNotNull(findClass(ClassId.fromString("derived/Derived"))).annotations.single()
        assertEquals(ClassId.fromString("base/Marker"), annotation.classId)
        assertNotNull(annotation.constructorSymbol)
      }
    }
  }

  @Test
  fun modulesThatNameTheSameJarShareItsLibraryModule() {
    val shared = jar("shared", "lib/Shared.java" to "package lib; public class Shared {}")
    val other = jar("other", "lib/Other.java" to "package lib; public class Other {}")
    val input =
      AnalysisInput(
        listOf(
          module(":a", source("A.kt", "fun a() = lib.Shared()"), shared),
          module(":b", source("B.kt", "fun b() = lib.Shared()"), shared, other),
          module(":c", source("C.kt", "fun c() = lib.Other()"), other),
        )
      )

    val shape = AltitudeSession.open(input).use { it.shape }

    // The JDK is the third library module.
    assertEquals(SessionShape(sourceModules = 3, libraryModules = 3, classpathRoots = 2), shape)
  }

  private fun sites(module: ModuleInput) =
    AltitudeSession.open(AnalysisInput(listOf(module))).use(::collectCallSites)

  private fun module(name: String, source: SourceInput, vararg classpath: Path) =
    ModuleInput(name, sources = listOf(source), classpath = classpath.toList())

  private fun source(name: String, text: String): SourceInput {
    val file = temp.resolve("src").createDirectories().resolve(name)
    file.writeText(text)
    return SourceInput(file, name, generated = false)
  }

  private fun jar(
    name: String,
    vararg sources: Pair<String, String>,
    classpath: Path? = null,
  ): Path {
    val classes = temp.resolve("$name-classes").createDirectories()
    val files =
      sources.map { (path, text) ->
        temp.resolve("$name-src").resolve(path).apply {
          parent.createDirectories()
          writeText(text)
        }
      }
    val arguments = buildList {
      add("-d")
      add(classes.toString())
      if (classpath != null) addAll(listOf("-cp", classpath.toString()))
      files.mapTo(this) { it.toString() }
    }
    val errors = ByteArrayOutputStream()
    val compiler =
      assertNotNull(ToolProvider.getSystemJavaCompiler(), "the tests need a JDK with javac")
    assertEquals(0, compiler.run(null, null, errors, *arguments.toTypedArray()), errors.toString())
    val jar = temp.resolve("$name.jar")
    JarOutputStream(jar.outputStream()).use { out ->
      for (file in classes.walk().filter { it.isRegularFile() }) {
        out.putNextEntry(ZipEntry(file.relativeTo(classes).joinToString("/")))
        out.write(file.readBytes())
        out.closeEntry()
      }
    }
    return jar
  }

  private fun greeter(method: String) =
    "package lib; public class Greeter { public void $method() {} }"
}
