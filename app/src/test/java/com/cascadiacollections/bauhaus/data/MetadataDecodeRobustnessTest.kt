package com.cascadiacollections.bauhaus.data

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import java.time.LocalDate
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

/**
 * The metadata documents are assembled from many museum APIs, and a field of
 * the wrong JSON type (a numeric year where a string belongs, an object where a
 * list belongs) must cost that field, not the day: the image exists either way,
 * and the worker treats an undecodable document as a permanent failure.
 */
class MetadataDecodeRobustnessTest {

    @Test
    fun `a numeric artwork date is kept as text`() = runTest {
        val metadata = decode("""{"title":"Wheat Field","date":1889,"published_date":"2026-12-15"}""")

        assertThat(metadata.title).isEqualTo("Wheat Field")
        assertThat(metadata.date).isEqualTo("1889")
        assertThat(metadata.publishedDate).isEqualTo(LocalDate.of(2026, 12, 15))
    }

    @Test
    fun `numbers written as strings or whole floats still size the preview`() = runTest {
        val metadata = decode(
            """{"variants":[{"type":"stylized","width":"3736","height":2652.0,"size_bytes":"4597135"}]}"""
        )

        assertThat(metadata.aspectRatio).isEqualTo(3736f / 2652f)
        assertThat(metadata.stylizedVariant?.sizeBytes).isEqualTo(4_597_135L)
    }

    @Test
    fun `a malformed licence block or variant list costs only that field`() = runTest {
        val metadata = decode(
            """{"title":"T","license_details":"CC0-1.0","variants":{"type":"stylized"},"license":"CC0-1.0"}"""
        )

        assertThat(metadata.title).isEqualTo("T")
        assertThat(metadata.licenseDetails).isNull()
        assertThat(metadata.variants).containsExactly()
        assertThat(metadata.licenseLabel).isEqualTo("CC0-1.0")
    }

    @Test
    fun `null and malformed entries in the variant list are skipped`() = runTest {
        val metadata = decode(
            """{"variants":[null,"x",{"type":"stylized","width":10,"height":5},{"type":"original","width":[1]}]}"""
        )

        assertThat(metadata.variants.map { it.type }).containsExactly("stylized", "original")
        assertThat(metadata.aspectRatio).isEqualTo(2f)
    }

    @Test
    fun `an archive page with a stray entry keeps the dates it can read`() = runTest {
        val page = BauhausApi(clientResponding("""{"dates":["2026-12-15",20261214,null,{"d":1},"2026-12-13"]}"""))
            .fetchArchivePage(LocalDate.of(2026, 12, 16))

        assertThat(page.publishedDates).containsExactly(LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 13))
    }

    @Test
    fun `a document that is not a JSON object is still a decode failure`() = runTest {
        for (body in listOf("""["2026-12-15"]""", "\"today\"", """{"title":""", "<html>")) {
            assertFailure { BauhausApi(clientResponding(body)).fetchTodayMetadata() }
                .isInstanceOf<BauhausDecodeException>()
        }
    }

    /**
     * Seeded walk over the live document's fields: each case replaces a few of
     * them with values of every other JSON type. Decoding must succeed, and every
     * field left alone must come through unchanged.
     */
    @Test
    fun `wrong-typed fields never fail the document or disturb the other fields`() = runTest {
        val random = Random(MUTATION_SEED)
        val live = Json.parseToJsonElement(LIVE_TODAY).jsonObject
        val baseline = decode(LIVE_TODAY)
        val topLevelReaders = topLevelReaders(baseline)

        repeat(MUTATION_CASES) { case ->
            val mutatedKeys = live.keys.shuffled(random).take(random.nextInt(1, 4)).toSet()
            val mutated = JsonObject(
                live.mapValues { (key, value) ->
                    if (key in mutatedKeys) WRONG_VALUES.random(random) else mutateNested(value, random)
                }
            )

            val metadata = try {
                decode(mutated.toString())
            } catch (e: BauhausDecodeException) {
                throw AssertionError("case $case failed to decode: $mutated", e)
            }

            for ((key, read) in topLevelReaders) {
                if (key !in mutatedKeys) {
                    assertThat(read(metadata), "case $case, $key of $mutated").isEqualTo(read(baseline))
                }
            }
        }
    }

    /** Leaves [value] alone, or for nested shapes sometimes breaks one inner field. */
    private fun mutateNested(value: JsonElement, random: Random): JsonElement = when {
        random.nextInt(4) != 0 -> value

        value is JsonObject && value.isNotEmpty() -> {
            val key = value.keys.random(random)
            JsonObject(value + (key to WRONG_VALUES.random(random)))
        }

        value is JsonArray && value.isNotEmpty() -> JsonArray(value.map { mutateNested(it, random) })

        else -> value
    }

    private suspend fun decode(body: String): ArtworkMetadata = BauhausApi(clientResponding(body)).fetchTodayMetadata()

    private fun clientResponding(body: String): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }
        .build()

    private companion object {
        const val MUTATION_SEED = 20261215
        const val MUTATION_CASES = 3_000

        val WRONG_VALUES: List<JsonElement> = listOf(
            JsonPrimitive(1789),
            JsonPrimitive(-1),
            JsonPrimitive(2.5),
            JsonPrimitive(1e40),
            JsonPrimitive(true),
            JsonPrimitive(""),
            JsonPrimitive("not a date"),
            JsonNull,
            JsonObject(emptyMap()),
            JsonObject(mapOf("k" to JsonPrimitive(1))),
            JsonArray(emptyList()),
            JsonArray(listOf(JsonPrimitive(1), JsonNull, JsonPrimitive("x")))
        )

        /** The live `/api/today.json` of 2026-12-15, trimmed to the fields the app reads plus a few it does not. */
        val LIVE_TODAY = """
            {"aesthetic":{"score":8.34},"alpha":0.8,"artist":"Anonymous, British, 18th century",
             "date":"July 23, 1789","generated_at":"2026-12-15T04:14:27.149881+00:00","license":"CC0-1.0",
             "license_details":{"source":"met","source_url":"https://www.metmuseum.org/art/collection/search/398529",
               "type":"CC0-1.0","url":"https://creativecommons.org/publicdomain/zero/1.0/"},
             "license_url":"https://creativecommons.org/publicdomain/zero/1.0/","photographer":"","photographer_url":"",
             "published_date":"2026-12-15","source":"met",
             "source_url":"https://www.metmuseum.org/art/collection/search/398529",
             "style_artist":"Paul Gauguin","style_title":"Ia Orana Maria (Hail Mary)",
             "title":"A Peep at St. Peter or The Poet in a Pickle",
             "variants":[{"format":"image/jpeg","height":2652,"size_bytes":4597135,"type":"stylized",
               "url":"/api/2026-12-15","width":3736},
              {"format":"image/jpeg","height":2652,"size_bytes":4370726,"type":"original",
               "url":"/api/2026-12-15/original","width":3736}]}
        """.trimIndent()

        /** Each top-level key the app reads, with how to read it back. */
        fun topLevelReaders(sample: ArtworkMetadata): Map<String, (ArtworkMetadata) -> Any?> {
            check(sample.title.isNotEmpty())
            return mapOf(
                "title" to { it.title },
                "artist" to { it.artist },
                "source" to { it.source },
                "license" to { it.license },
                "date" to { it.date },
                "source_url" to { it.sourceUrl },
                "license_url" to { it.licenseUrl },
                "photographer" to { it.photographer },
                "photographer_url" to { it.photographerUrl },
                "style_title" to { it.styleTitle },
                "style_artist" to { it.styleArtist },
                "generated_at" to { it.generatedAt },
                "published_date" to { it.publishedDateRaw }
            )
        }
    }
}
