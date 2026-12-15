package com.ryanmoelter.altitude.extractor

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A build names the Parcelize jar built for the relocated compiler. The session runs the plugin
 * anyway, so `Point` gets the `writeToParcel` and `describeContents` Parcelize generates; without
 * the plugin the calls reach the `Parcelable` members.
 */
class ParcelizePluginTest {

  @Test
  fun parcelizeGeneratesTheParcelableMembers() {
    assertEquals(
      mapOf(
        "writeToParcel" to "fixture/parcelize/Point.writeToParcel",
        "describeContents" to "fixture/parcelize/Point.describeContents",
      ),
      callTargets(listOf(relocatedParcelize)),
    )
  }

  @Test
  fun withoutParcelizeTheCallsReachTheInterface() {
    assertEquals(
      mapOf(
        "writeToParcel" to "android/os/Parcelable.writeToParcel",
        "describeContents" to "android/os/Parcelable.describeContents",
      ),
      callTargets(emptyList()),
    )
  }

  private fun callTargets(plugins: List<Path>): Map<String, String?> {
    val module = Fixture.module("parcelize").copy(compilerPluginClasspath = plugins)
    return AltitudeSession.open(AnalysisInput(listOf(module)))
      .use(::collectCallSites)
      .filter { it.site == Site.CALL }
      .associate { it.text to it.symbol }
  }

  companion object {
    val relocatedParcelize: Path = Path.of(System.getProperty("altitude.relocatedPlugin"))
  }
}
