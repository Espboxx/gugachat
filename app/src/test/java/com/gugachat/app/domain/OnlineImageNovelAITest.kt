package com.gugachat.app.domain.images

import com.gugachat.app.data.api.OnlineImageGenerationDto
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Deflater

class OnlineImageNovelAITest {

    private val gatewayAllowedKeys = setOf(
        "width",
        "height",
        "steps",
        "scale",
        "sampler",
        "noise_schedule",
        "seed",
        "n_samples",
        "cfg_rescale",
        "negative_prompt",
        "ucPreset",
        "qualityToggle",
        "sm",
        "sm_dyn",
        "dynamic_thresholding",
        "skip_cfg_above_sigma",
        "image",
        "strength",
        "noise",
        "extra_noise_seed",
        "characterPrompts",
        "use_coords",
        "preserve_metadata",
    )

    @Test
    fun buildPayload_matchesStrictGatewaySchemaForV3AndV4WithCharacters() {
        val v3Defaults = OnlineImageNovelAI.defaultParamsForVersion(NovelAIVersion.V3)
        val v3Json = OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
            prompt = "1girl, silver hair",
            params = v3Defaults.copy(sm = true, smDyn = true, width = 835, height = 1210, noiseSchedule = "native"),
            modelId = "nai-diffusion-3",
        )
        assertTrue(v3Json.keys.all { it in gatewayAllowedKeys })
        assertEquals(832, v3Json["width"]!!.jsonPrimitive.content.toInt())
        assertEquals(1216, v3Json["height"]!!.jsonPrimitive.content.toInt())
        assertEquals("true", v3Json["sm"]!!.jsonPrimitive.content)
        assertEquals("native", v3Json["noise_schedule"]!!.jsonPrimitive.content)
        assertFalse(v3Json.containsKey("v4_prompt"))
        assertFalse(v3Json.containsKey("characterPrompts"))

        val v4Defaults = OnlineImageNovelAI.defaultParamsForVersion(NovelAIVersion.V4_5)
        val v4Json = OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
            prompt = "two friends at cafe",
            params = v4Defaults.copy(
                varietyPlus = true,
                steps = 40, // clamped to 28
                scale = 14.0, // clamped to 10.0
                sampler = "ddim_v3", // incompatible -> auto-normalized
                noiseSchedule = "native", // V4 does not allow native -> auto-normalized to karras
                useCoords = true,
                characters = listOf(
                    NovelAICharacterPrompt("girl smiling", "blurry", 0.25f, 0.5f),
                    NovelAICharacterPrompt("boy waving", "", 0.75f, 0.5f),
                    NovelAICharacterPrompt("", "", 0.5f, 0.5f), // blank entry filtered out
                ),
            ),
            modelId = "nai-diffusion-4-5-full",
            hasReferenceImages = true,
            isImg2Img = true,
        )
        assertTrue("Unexpected keys: ${v4Json.keys - gatewayAllowedKeys}", v4Json.keys.all { it in gatewayAllowedKeys })
        assertFalse(v4Json.containsKey("v4_prompt"))
        assertFalse(v4Json.containsKey("v4_negative_prompt"))
        assertFalse(v4Json.containsKey("reference_strength"))
        assertFalse(v4Json.containsKey("sm"))
        assertEquals("k_euler_ancestral", v4Json["sampler"]!!.jsonPrimitive.content)
        assertEquals("karras", v4Json["noise_schedule"]!!.jsonPrimitive.content)
        assertEquals(28, v4Json["steps"]!!.jsonPrimitive.content.toInt())
        assertEquals(10.0, v4Json["scale"]!!.jsonPrimitive.content.toDouble(), 0.001)
        assertEquals("true", v4Json["use_coords"]!!.jsonPrimitive.content)
        assertTrue(v4Json.containsKey("strength"))

        val chars = v4Json["characterPrompts"]!!.jsonArray
        assertEquals(2, chars.size)
        val ch0 = chars[0].jsonObject
        assertEquals("girl smiling", ch0["prompt"]!!.jsonPrimitive.content)
        assertEquals("blurry", ch0["uc"]!!.jsonPrimitive.content)
        val center0 = ch0["center"]!!.jsonObject
        assertEquals(0.25, center0["x"]!!.jsonPrimitive.content.toDouble(), 0.001)
        assertEquals(0.5, center0["y"]!!.jsonPrimitive.content.toDouble(), 0.001)
    }

    @Test
    fun buildAndParseNovelAIPayload_roundTripsGatewayCharacterPromptsAndLegacyV4Prompt() {
        val original = OnlineImageNovelAI.defaultParamsForVersion(NovelAIVersion.V4_5).copy(
            negativePrompt = "bad hands, watermark",
            width = 1024,
            height = 1024,
            steps = 28,
            scale = 6.2,
            cfgRescale = 0.25,
            noiseSchedule = "exponential",
            seed = 123456789L,
            varietyPlus = true,
            useCoords = false,
            characters = listOf(
                NovelAICharacterPrompt("1girl, silver hair", "hat", 0.3f, 0.5f),
                NovelAICharacterPrompt("1boy, black coat", "glasses", 0.7f, 0.5f),
            ),
        )

        val wire = OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
            prompt = "rooftop at sunset",
            params = original,
            modelId = "novelai-custom-alias",
            upstreamModel = "nai-diffusion-4-5-full",
        )
        assertTrue(wire.keys.all { it in gatewayAllowedKeys })
        assertEquals("false", wire["use_coords"]!!.jsonPrimitive.content)
        assertEquals(2, OnlineImageNovelAI.countCharactersInPayload(wire))

        val restored = OnlineImageNovelAI.parseNovelAIParams(
            raw = wire,
            modelId = "novelai-custom-alias",
            upstreamModel = "nai-diffusion-4-5-full",
        )
        assertEquals("bad hands, watermark", restored.negativePrompt)
        assertEquals(1024, restored.width)
        assertEquals(1024, restored.height)
        assertEquals(28, restored.steps)
        assertEquals(6.2, restored.scale, 0.01)
        assertEquals(0.25, restored.cfgRescale, 0.01)
        assertEquals("exponential", restored.noiseSchedule)
        assertEquals(123456789L, restored.seed)
        assertTrue(restored.varietyPlus)
        assertFalse(restored.useCoords)
        assertEquals(2, restored.characters.size)
        assertEquals("1girl, silver hair", restored.characters[0].prompt)
        assertEquals("hat", restored.characters[0].negativePrompt)
        assertEquals(0.3f, restored.characters[0].centerX, 0.01f)
        assertEquals(0.5f, restored.characters[0].centerY, 0.01f)
        assertEquals("1boy, black coat", restored.characters[1].prompt)
        assertEquals("glasses", restored.characters[1].negativePrompt)
        assertEquals(0.7f, restored.characters[1].centerX, 0.01f)

        // Also ensure upstream-expanded v4_prompt history payloads still parse cleanly!
        val legacyHistory = buildJsonObject {
            put("steps", 24)
            put(
                "v4_prompt",
                buildJsonObject {
                    put("use_coords", true)
                    put(
                        "caption",
                        buildJsonObject {
                            put("base_caption", "moonlit shrine")
                            put(
                                "char_captions",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("char_caption", "miko")
                                            put(
                                                "centers",
                                                buildJsonArray {
                                                    add(buildJsonObject { put("x", 0.3); put("y", 0.7) })
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            put(
                "v4_negative_prompt",
                buildJsonObject {
                    put(
                        "caption",
                        buildJsonObject {
                            put("base_caption", "lowres")
                            put(
                                "char_captions",
                                buildJsonArray {
                                    add(buildJsonObject { put("char_caption", "blurry") })
                                },
                            )
                        },
                    )
                },
            )
        }
        val fromLegacy = OnlineImageNovelAI.parseNovelAIParams(legacyHistory, modelId = "nai-diffusion-4-5-full")
        assertTrue(fromLegacy.useCoords)
        assertEquals("lowres", fromLegacy.negativePrompt)
        assertEquals(1, fromLegacy.characters.size)
        assertEquals("miko", fromLegacy.characters[0].prompt)
        assertEquals("blurry", fromLegacy.characters[0].negativePrompt)
        assertEquals(0.3f, fromLegacy.characters[0].centerX, 0.01f)
        assertEquals(0.7f, fromLegacy.characters[0].centerY, 0.01f)
        assertEquals(1, OnlineImageNovelAI.countCharactersInPayload(legacyHistory))
    }

    @Test
    fun gridHelpers_assignDistinctSlotsAndFormatA1ToE5Labels() {
        val first = OnlineImageNovelAI.nextDefaultCharacterPosition(emptyList())
        assertEquals(0.5f to 0.5f, first)
        assertEquals("C3 (0.5, 0.5)", OnlineImageNovelAI.formatCoordinateLabel(first.first, first.second))

        val second = OnlineImageNovelAI.nextDefaultCharacterPosition(
            listOf(NovelAICharacterPrompt(centerX = first.first, centerY = first.second)),
        )
        assertEquals(0.3f to 0.5f, second)
        assertEquals("B3 (0.3, 0.5)", OnlineImageNovelAI.formatCoordinateLabel(second.first, second.second))
        assertEquals("A1 (0.1, 0.1)", OnlineImageNovelAI.formatCoordinateLabel(0.1f, 0.1f))
        assertEquals("E5 (0.9, 0.9)", OnlineImageNovelAI.formatCoordinateLabel(0.9f, 0.9f))
        assertEquals("(0.25, 0.62)", OnlineImageNovelAI.formatCoordinateLabel(0.25f, 0.62f))
    }

    @Test
    fun decrisperDynamicThresholding_serializesParsesAliasesAndPreservesAcrossVersions() {
        for (version in NovelAIVersion.entries) {
            val defaults = OnlineImageNovelAI.defaultParamsForVersion(version)
            assertFalse(defaults.dynamicThresholding)
            val modelId = when (version) {
                NovelAIVersion.V3 -> "nai-diffusion-3"
                NovelAIVersion.V4 -> "nai-diffusion-4-full"
                NovelAIVersion.V4_5 -> "nai-diffusion-5-full"
            }
            val defaultWire = OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
                prompt = "1girl, landscape",
                params = defaults,
                modelId = modelId,
            )
            assertTrue(defaultWire.keys.all { it in gatewayAllowedKeys })
            assertEquals("false", defaultWire["dynamic_thresholding"]!!.jsonPrimitive.content)

            val enabledWire = OnlineImageNovelAI.buildNovelAIPayloadJsonObject(
                prompt = "1girl, landscape",
                params = defaults.copy(dynamicThresholding = true),
                modelId = modelId,
            )
            assertTrue(enabledWire.keys.all { it in gatewayAllowedKeys })
            assertEquals("true", enabledWire["dynamic_thresholding"]!!.jsonPrimitive.content)
            assertTrue(OnlineImageNovelAI.parseNovelAIParams(enabledWire, modelId = modelId).dynamicThresholding)
        }

        val camelAlias = buildJsonObject { put("dynamicThresholding", true) }
        assertTrue(OnlineImageNovelAI.parseNovelAIParams(camelAlias, modelId = "nai-diffusion-5-full").dynamicThresholding)

        val decrisperAlias = buildJsonObject { put("decrisper", true) }
        assertTrue(OnlineImageNovelAI.parseNovelAIParams(decrisperAlias, modelId = "nai-diffusion-5-full").dynamicThresholding)

        val v3WithDecrisper = OnlineImageNovelAI.defaultParamsForVersion(NovelAIVersion.V3).copy(
            sm = true,
            dynamicThresholding = true,
        )
        val adaptedToV5 = OnlineImageNovelAI.adaptParamsForVersion(v3WithDecrisper, NovelAIVersion.V4_5)
        assertTrue(adaptedToV5.dynamicThresholding)
        assertFalse(adaptedToV5.sm)
        val adaptedBackToV3 = OnlineImageNovelAI.adaptParamsForVersion(adaptedToV5, NovelAIVersion.V3)
        assertTrue(adaptedBackToV3.dynamicThresholding)
    }

    @Test
    fun extractSeedFromJson_validatesBoundsAndHandlesMissing() {
        assertNull(OnlineImageNovelAI.extractSeedFromJson(null))
        assertNull(OnlineImageNovelAI.extractSeedFromJson(buildJsonObject { put("steps", 28) }))
        assertEquals(0L, OnlineImageNovelAI.extractSeedFromJson(buildJsonObject { put("seed", 0L) }))
        assertEquals(
            OnlineImageNovelAI.MAX_SEED,
            OnlineImageNovelAI.extractSeedFromJson(buildJsonObject { put("seed", OnlineImageNovelAI.MAX_SEED) }),
        )
        assertNull(OnlineImageNovelAI.extractSeedFromJson(buildJsonObject { put("seed", -1L) }))
        assertNull(OnlineImageNovelAI.extractSeedFromJson(buildJsonObject { put("seed", OnlineImageNovelAI.MAX_SEED + 1L) }))
        assertNull(OnlineImageNovelAI.extractSeedFromJson(buildJsonObject { put("seed", "not-a-number") }))
    }

    @Test
    fun applySeedDecision_reusesOrClearsSeedWithoutAlteringOtherParams() {
        val base = OnlineImageNovelAI.defaultParamsForVersion(NovelAIVersion.V4_5).copy(
            negativePrompt = "bad hands",
            steps = 24,
            scale = 6.5,
            seed = 111222333L,
            dynamicThresholding = true,
            characters = listOf(NovelAICharacterPrompt("1girl", "blurry", 0.3f, 0.5f)),
        )

        val kept = OnlineImageNovelAI.applySeedDecision(base, reuseSeed = true, resolvedSeed = 987654321L)
        assertEquals(987654321L, kept.seed)
        assertEquals("bad hands", kept.negativePrompt)
        assertEquals(24, kept.steps)
        assertEquals(6.5, kept.scale, 0.0001)
        assertTrue(kept.dynamicThresholding)
        assertEquals(1, kept.characters.size)

        val keptExisting = OnlineImageNovelAI.applySeedDecision(base, reuseSeed = true, resolvedSeed = null)
        assertEquals(111222333L, keptExisting.seed)

        val randomized = OnlineImageNovelAI.applySeedDecision(base, reuseSeed = false, resolvedSeed = 987654321L)
        assertNull(randomized.seed)
        assertEquals("bad hands", randomized.negativePrompt)
        assertEquals(24, randomized.steps)
        assertTrue(randomized.dynamicThresholding)
        assertEquals(1, randomized.characters.size)
    }

    @Test
    fun extractSeedFromPngBytes_readsTextZtxtItxtAndRejectsNonPng() {
        val commentJson = """{"prompt":"1girl, moonlit garden","steps":28,"seed":3141592653,"scale":5.5}"""

        val textPng = buildMinimalPngWithChunks(
            listOf("tEXt" to buildTextChunkPayload("Comment", commentJson)),
        )
        assertEquals(3141592653L, OnlineImageNovelAI.extractSeedFromPngBytes(textPng))

        val ztxtPng = buildMinimalPngWithChunks(
            listOf("zTXt" to buildZtxtChunkPayload("Comment", commentJson)),
        )
        assertEquals(3141592653L, OnlineImageNovelAI.extractSeedFromPngBytes(ztxtPng))

        val itxtPlainPng = buildMinimalPngWithChunks(
            listOf("iTXt" to buildItxtChunkPayload("Comment", commentJson, compressed = false)),
        )
        assertEquals(3141592653L, OnlineImageNovelAI.extractSeedFromPngBytes(itxtPlainPng))

        val itxtCompressedPng = buildMinimalPngWithChunks(
            listOf("iTXt" to buildItxtChunkPayload("Comment", commentJson, compressed = true)),
        )
        assertEquals(3141592653L, OnlineImageNovelAI.extractSeedFromPngBytes(itxtCompressedPng))

        val directSeedPng = buildMinimalPngWithChunks(
            listOf("tEXt" to buildTextChunkPayload("seed", "424242")),
        )
        assertEquals(424242L, OnlineImageNovelAI.extractSeedFromPngBytes(directSeedPng))

        val noMetaPng = buildMinimalPngWithChunks(emptyList())
        assertNull(OnlineImageNovelAI.extractSeedFromPngBytes(noMetaPng))

        val badJsonPng = buildMinimalPngWithChunks(
            listOf("tEXt" to buildTextChunkPayload("Comment", "not valid json")),
        )
        assertNull(OnlineImageNovelAI.extractSeedFromPngBytes(badJsonPng))

        assertNull(OnlineImageNovelAI.extractSeedFromPngBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertNull(OnlineImageNovelAI.extractSeedFromPngBytes(ByteArray(0)))
    }

    @Test
    fun isNovelAIGeneration_detectsByPayloadProviderOrModel() {
        assertTrue(
            OnlineImageStudioUtils.isNovelAIGeneration(
                OnlineImageGenerationDto(id = "g1", provider = "openai", model = "custom", novelai = buildJsonObject { put("steps", 28) }),
            ),
        )
        assertTrue(
            OnlineImageStudioUtils.isNovelAIGeneration(
                OnlineImageGenerationDto(id = "g2", provider = "novelai", model = "any-model"),
            ),
        )
        assertTrue(
            OnlineImageStudioUtils.isNovelAIGeneration(
                OnlineImageGenerationDto(id = "g3", provider = "custom", model = "nai-diffusion-4-5-full"),
            ),
        )
        assertFalse(
            OnlineImageStudioUtils.isNovelAIGeneration(
                OnlineImageGenerationDto(id = "g4", provider = "openai", model = "gpt-image-1"),
            ),
        )
    }

    private fun buildMinimalPngWithChunks(extraChunks: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteBuffer.allocate(13)
            .putInt(1)
            .putInt(1)
            .put(8)
            .put(2)
            .put(0)
            .put(0)
            .put(0)
            .array()
        writePngChunk(out, "IHDR", ihdr)
        for ((type, payload) in extraChunks) {
            writePngChunk(out, type, payload)
        }
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        out.write(ByteBuffer.allocate(4).putInt(data.size).array())
        out.write(typeBytes)
        out.write(data)
        out.write(ByteBuffer.allocate(4).putInt(crc).array())
    }

    private fun buildTextChunkPayload(keyword: String, text: String): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(keyword.toByteArray(StandardCharsets.ISO_8859_1))
        baos.write(0)
        baos.write(text.toByteArray(StandardCharsets.UTF_8))
        return baos.toByteArray()
    }

    private fun buildZtxtChunkPayload(keyword: String, text: String): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(keyword.toByteArray(StandardCharsets.ISO_8859_1))
        baos.write(0)
        baos.write(0) // zlib deflate
        baos.write(deflateBytes(text.toByteArray(StandardCharsets.UTF_8)))
        return baos.toByteArray()
    }

    private fun buildItxtChunkPayload(keyword: String, text: String, compressed: Boolean): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(keyword.toByteArray(StandardCharsets.ISO_8859_1))
        baos.write(0)
        baos.write(if (compressed) 1 else 0)
        baos.write(0) // compression method
        baos.write(0) // empty language tag
        baos.write(0) // empty translated keyword
        val textBytes = text.toByteArray(StandardCharsets.UTF_8)
        baos.write(if (compressed) deflateBytes(textBytes) else textBytes)
        return baos.toByteArray()
    }

    private fun deflateBytes(input: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }
}
