package io.horizontalsystems.thorchainkit.models

// Cosmos Hub (cosmoshub-4) bank denom notation. Only the native settlement asset
// ("uatom" <-> GAIA.ATOM, 6 decimals) is resolved; IBC and unknown denoms return null
// cleanly without crashing.
object CosmosAssetResolver : AssetResolver {

    override val nativeDenom = "uatom"
    override val decimals = 6

    val nativeAsset = Asset(chain = "GAIA", symbol = "ATOM", ticker = "ATOM")

    override fun assetFor(denom: String): Asset? {
        return when (denom.lowercase()) {
            nativeDenom, "gaia.atom" -> nativeAsset
            else -> null
        }
    }

    override fun denomFor(asset: Asset): String? {
        return if (asset == nativeAsset) nativeDenom else null
    }
}
