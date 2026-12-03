package com.gugachat.app.domain.images

import com.gugachat.app.data.api.GroupModelFreeQuotaStatusDto
import com.gugachat.app.data.api.OnlineImageCanvasSizeDto
import com.gugachat.app.data.api.OnlineImageKeyDto
import com.gugachat.app.data.api.OnlineImageKeyPricingDto
import com.gugachat.app.data.api.OnlineImageModelDto
import com.gugachat.app.data.api.OnlineImageModelPriceHintDto
import com.gugachat.app.data.api.OnlineImageParameterPricingDto
import com.gugachat.app.data.api.OnlineImageParameterSchemaDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineImageStudioTest {

    @Test
    fun estimateCost_respectsFreeQuotaServerPricingAndIgnoresOpusFreeTier() {
        val freeModel = OnlineImageModelDto(
            id = "gpt-image-1",
            provider = "openai",
            transport = "images",
            free_quota = GroupModelFreeQuotaStatusDto(remaining = 3.0, daily_limit = 5.0),
        )
        val freeEst = OnlineImageStudioUtils.estimateGenerationCost(null, freeModel, "1:1", "1K", 1)
        assertTrue(freeEst.isFreeByQuota)
        assertEquals(0.0, freeEst.amountUsd!!, 0.0001)

        // Even when server schema sets opus_free_tier = true, follow real server pricing instead of $0.00 Opus Free.
        val naiAnlasModel = OnlineImageModelDto(
            id = "nai-diffusion-4-5-full",
            provider = "novelai",
            transport = "novelai",
            parameter_schema = OnlineImageParameterSchemaDto(
                pricing = OnlineImageParameterPricingDto(opus_free_tier = true, anlas_usd = 0.002, profit_multiplier = 1.0),
            ),
        )
        val naiAnlasEst = OnlineImageStudioUtils.estimateGenerationCost(
            null,
            naiAnlasModel,
            "2:3",
            "1K",
            1,
            novelAISteps = 28,
            novelAIWidth = 832,
            novelAIHeight = 1216,
        )
        assertFalse(naiAnlasEst.isFreeByQuota)
        assertTrue(naiAnlasEst.amountUsd!! > 0.0)
        assertFalse(naiAnlasEst.label.contains("Opus", ignoreCase = true))

        // Explicit server fixed_price_usd on NovelAI model takes priority over Anlas fallback.
        val naiFixedModel = naiAnlasModel.copy(
            parameter_schema = OnlineImageParameterSchemaDto(
                pricing = OnlineImageParameterPricingDto(
                    opus_free_tier = true,
                    fixed_price_usd = 0.01,
                    anlas_usd = 0.002,
                ),
            ),
        )
        val naiFixedEst = OnlineImageStudioUtils.estimateGenerationCost(
            OnlineImageKeyDto(id = 1L, name = "novelai", pricing = OnlineImageKeyPricingDto(rate_multiplier = 1.0)),
            naiFixedModel,
            "2:3",
            "1K",
            2,
            novelAISteps = 28,
            novelAIWidth = 832,
            novelAIHeight = 1216,
        )
        assertEquals(0.02, naiFixedEst.amountUsd!!, 0.0001)
        assertEquals("~$0.02", naiFixedEst.label)

        // Explicit server key model_prices overrides catalog fixed_price_usd & opus_free_tier,
        // prefers exact model match over prefix substring, and respects billing_mode="image" count scaling.
        val serverNaiKey = OnlineImageKeyDto(
            id = -118L,
            name = "novelai",
            pricing = OnlineImageKeyPricingDto(
                rate_multiplier = 1.0,
                model_prices = listOf(
                    OnlineImageModelPriceHintDto(
                        models = listOf("nai-diffusion-5-full", "nai-diffusion-5-curated"),
                        billing_mode = "image",
                        per_request_price = 0.05,
                    ),
                    OnlineImageModelPriceHintDto(
                        models = listOf("nai-diffusion-5-full-medium"),
                        billing_mode = "image",
                        per_request_price = 0.02,
                    ),
                    OnlineImageModelPriceHintDto(
                        models = listOf("nai-diffusion-4-5-full", "nai-diffusion-3"),
                        billing_mode = "image",
                        per_request_price = 0.006,
                    ),
                ),
            ),
        )
        val nai45WithCatalogFallback = naiAnlasModel.copy(
            parameter_schema = OnlineImageParameterSchemaDto(
                pricing = OnlineImageParameterPricingDto(
                    billing_mode = "per_image",
                    fixed_price_usd = 0.09,
                    opus_free_tier = true,
                ),
            ),
        )
        val nai45Est = OnlineImageStudioUtils.estimateGenerationCost(
            serverNaiKey,
            nai45WithCatalogFallback,
            "2:3",
            "1K",
            1,
            novelAISteps = 28,
            novelAIWidth = 832,
            novelAIHeight = 1216,
        )
        assertEquals(0.006, nai45Est.amountUsd!!, 0.0001)
        assertEquals("~$0.006", nai45Est.label)

        val nai45BatchEst = OnlineImageStudioUtils.estimateGenerationCost(
            serverNaiKey,
            nai45WithCatalogFallback,
            "2:3",
            "1K",
            3,
            novelAISteps = 28,
            novelAIWidth = 832,
            novelAIHeight = 1216,
        )
        assertEquals(0.018, nai45BatchEst.amountUsd!!, 0.0001)
        assertEquals("~$0.018", nai45BatchEst.label)

        val nai5MediumEst = OnlineImageStudioUtils.estimateGenerationCost(
            serverNaiKey,
            nai45WithCatalogFallback.copy(id = "nai-diffusion-5-full-medium"),
            "2:3",
            "1K",
            1,
            novelAISteps = 28,
            novelAIWidth = 832,
            novelAIHeight = 1216,
        )
        assertEquals(0.02, nai5MediumEst.amountUsd!!, 0.0001)
        assertEquals("~$0.02", nai5MediumEst.label)

        val paidKey = OnlineImageKeyDto(
            id = -7L,
            name = "Image Group",
            pricing = OnlineImageKeyPricingDto(rate_multiplier = 1.5, image_price_2k = 0.04),
        )
        val paidModel = OnlineImageModelDto(id = "gemini-image", provider = "gemini", transport = "generateContent")
        val paidEst = OnlineImageStudioUtils.estimateGenerationCost(paidKey, paidModel, "16:9", "2K", 2)
        assertEquals(0.12, paidEst.amountUsd!!, 0.0001)
    }

    @Test
    fun computeCanvasDimensions_usesSchemaAndFallbackMultiplesOf64() {
        val model = OnlineImageModelDto(
            id = "m1",
            provider = "openai",
            transport = "images",
            canvas_sizes = listOf(OnlineImageCanvasSizeDto(1792, 1024, "16:9", "2K")),
        )
        assertEquals(1792 to 1024, OnlineImageStudioUtils.computeCanvasDimensions("16:9", "2K", model))
        val fallback = OnlineImageStudioUtils.computeCanvasDimensions("16:9", "1K", null)
        assertEquals(0, fallback.first % 64)
        assertEquals(0, fallback.second % 64)
        assertTrue(fallback.first > fallback.second)
    }

    @Test
    fun estimateCost_formatsUsdWithDotDecimalUnderNonUsLocale() {
        val prevLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val paidKey = OnlineImageKeyDto(
                id = -7L,
                name = "Image Group",
                pricing = OnlineImageKeyPricingDto(rate_multiplier = 1.5, image_price_2k = 0.04),
            )
            val paidModel = OnlineImageModelDto(id = "gemini-image", provider = "gemini", transport = "generateContent")
            val paidEst = OnlineImageStudioUtils.estimateGenerationCost(paidKey, paidModel, "16:9", "2K", 2)
            assertEquals("~$0.12", paidEst.label)
        } finally {
            java.util.Locale.setDefault(prevLocale)
        }
    }
}
