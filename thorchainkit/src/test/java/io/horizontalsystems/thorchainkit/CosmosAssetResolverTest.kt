package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.models.Asset
import io.horizontalsystems.thorchainkit.models.CosmosAssetResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CosmosAssetResolverTest {

    private val resolver = CosmosAssetResolver

    @Test
    fun config() {
        assertEquals("uatom", resolver.nativeDenom)
        assertEquals(6, resolver.decimals)
        assertEquals(Asset("GAIA", "ATOM", "ATOM"), resolver.nativeAsset)
    }

    @Test
    fun assetFor_nativeUatom() {
        assertEquals(Asset("GAIA", "ATOM", "ATOM"), resolver.assetFor("uatom"))
        assertEquals(Asset("GAIA", "ATOM", "ATOM"), resolver.assetFor("UATOM"))
        assertEquals(Asset("GAIA", "ATOM", "ATOM"), resolver.assetFor("GAIA.ATOM"))
        assertEquals(Asset("GAIA", "ATOM", "ATOM"), resolver.assetFor("gaia.atom"))
    }

    @Test
    fun denomFor_nativeAtom() {
        assertEquals("uatom", resolver.denomFor(Asset("GAIA", "ATOM", "ATOM")))
        assertEquals("uatom", resolver.denomFor(resolver.nativeAsset))
    }

    @Test
    fun roundTrip_uatomAndGaiaAtom() {
        val asset = resolver.assetFor("uatom")!!
        assertEquals("GAIA.ATOM", asset.toString())
        assertEquals("uatom", resolver.denomFor(asset))
    }

    @Test
    fun assetFor_unknownAndIbcDenoms_returnNullCleanly() {
        listOf(
            "ibc/27394FB092D2ECCD56123C74F36E4C1F926001CEADA9CA97EA622B25F41E5EB2",
            "ibc/F082B65C88E4B6D5EF1DB243CDA1D331D002759E938A0F5CD3FFDC5D53B3E349",
            "factory/cosmos1abc/token",
            "uosmo",
            "atom",
            "rune",
            "cacao",
            "BTC.BTC",
            "",
            "   "
        ).forEach { denom ->
            assertNull("Expected null for unknown denom: $denom", resolver.assetFor(denom))
        }
    }

    @Test
    fun denomFor_unknownAssets_returnNullCleanly() {
        listOf(
            Asset("THOR", "RUNE", "RUNE"),
            Asset("MAYA", "CACAO", "CACAO"),
            Asset("GAIA", "ATOM", "ATOM", synth = true),
            Asset("GAIA", "ATOM", "ATOM", trade = true),
            Asset("GAIA", "ATOM", "ATOM", secured = true),
            Asset("GAIA", "USDC", "USDC")
        ).forEach { asset ->
            assertNull("Expected null for unknown asset: $asset", resolver.denomFor(asset))
        }
    }
}
