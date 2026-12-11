package io.horizontalsystems.thorchainkit

import com.google.gson.Gson
import com.google.gson.JsonParser
import cosmos.bank.v1beta1.Tx as BankTx
import cosmos.tx.v1beta1.TxOuterClass
import fr.acinq.secp256k1.Secp256k1
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.hdwalletkit.Utils
import io.horizontalsystems.thorchainkit.ThorchainKit.SyncState
import io.horizontalsystems.thorchainkit.database.TransactionSyncerStorage
import io.horizontalsystems.thorchainkit.models.AccountInfo
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.models.AddressValidationException
import io.horizontalsystems.thorchainkit.models.Asset
import io.horizontalsystems.thorchainkit.models.CosmosAssetResolver
import io.horizontalsystems.thorchainkit.models.Transaction
import io.horizontalsystems.thorchainkit.network.AccountResponse
import io.horizontalsystems.thorchainkit.network.BalancesResponse
import io.horizontalsystems.thorchainkit.network.BroadcastRequest
import io.horizontalsystems.thorchainkit.network.BroadcastResponse
import io.horizontalsystems.thorchainkit.network.CoinResponse
import io.horizontalsystems.thorchainkit.network.CosmosHistoryProvider
import io.horizontalsystems.thorchainkit.network.CosmosTx
import io.horizontalsystems.thorchainkit.network.CosmosTxResponse
import io.horizontalsystems.thorchainkit.network.CosmosTxSearchResponse
import io.horizontalsystems.thorchainkit.network.FeemarketGasPricesResponse
import io.horizontalsystems.thorchainkit.network.InvalidProviderResponse
import io.horizontalsystems.thorchainkit.network.LatestBlockResponse
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.NodeInfoResponse
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import io.horizontalsystems.thorchainkit.network.TxByHashResponse
import io.horizontalsystems.thorchainkit.network.TxResponse
import io.horizontalsystems.thorchainkit.sync.TransactionSyncer
import io.horizontalsystems.thorchainkit.transaction.Signer
import io.horizontalsystems.thorchainkit.transaction.TransactionSender
import io.horizontalsystems.thorchainkit.transaction.TxBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException
import java.math.BigInteger
import java.net.URL
import java.time.Instant
import java.util.Base64

class CosmosMainnetTest {

    // Standard BIP39 test mnemonic; expected values independently derived
    // (pure-python BIP32/secp256k1/bech32) at m/44'/118'/0'/0/0
    private val mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val seed = Mnemonic().toSeed(mnemonic.split(" "))
    private val expectedPrivateKeyHex = "c4a48e2fce1481cd3294b4490f6678090ea98d3d0e5cd984558ab0968741b104"
    private val expectedPublicKeyHex = "024f4e2ad99c34d60b9ba6283c9431a8418af8673212961f97a77b6377fcd05b62"
    private val expectedAddress = "cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal4"
    private val recipientAddress = "cosmos1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqnrql8a"

    private val signer = Signer.getInstance(seed, Network.CosmosMainnet)
    private val fromAddress = Address.fromString(expectedAddress, Network.CosmosMainnet)
    private val toAddress = Address.fromString(recipientAddress, Network.CosmosMainnet)

    private fun cosmosProvider(vararg apis: FakeThornodeApi): ThornodeApiProvider =
        ThornodeApiProvider(
            apis = apis.toList(),
            protocolPath = Network.CosmosMainnet.protocolPath,
            isStandardCosmos = Network.CosmosMainnet.isStandardCosmos,
            expectedChainId = Network.CosmosMainnet.chainId
        )

    // -------------------------------------------------------------------------
    // Network configuration & capability flags
    // -------------------------------------------------------------------------

    @Test
    fun networkConfig_matchesCrossPlatformSpec() {
        val network = Network.CosmosMainnet
        assertEquals(20, network.id)
        assertEquals(118, network.coinType)
        assertEquals("cosmos", network.addressPrefix)
        assertEquals("cosmoshub-4", network.chainId)
        assertEquals(
            listOf(
                URL("https://cosmos-rest.publicnode.com/"),
                URL("https://cosmos-api.polkachu.com/"),
                URL("https://lcd-cosmoshub.keplr.app/"),
                URL("https://rest.lavenderfive.com/cosmoshub/")
            ),
            network.thornodeUrls
        )
        assertTrue(network.midgardUrls.isEmpty())
        assertEquals("cosmos", network.protocolPath)
        assertEquals("uatom", network.nativeDenom)
        assertEquals(6, network.decimals)
        assertEquals("GAIA", network.assetChainTag)
        assertEquals(CosmosAssetResolver, network.assetResolver)
        assertTrue(network.isStandardCosmos)

        // THORChain and Maya remain non-standard-Cosmos
        assertFalse(Network.Mainnet.isStandardCosmos)
        assertFalse(Network.Stagenet.isStandardCosmos)
        assertFalse(Network.MayaMainnet.isStandardCosmos)
    }

    // -------------------------------------------------------------------------
    // BIP-44 m/44'/118'/0'/0/0 key & Bech32 address golden vector
    // -------------------------------------------------------------------------

    @Test
    fun derivation_bip44CoinType118_goldenVector() {
        val privateKey = Signer.privateKey(seed, Network.CosmosMainnet)
        assertEquals(expectedPrivateKeyHex, privateKey.toString(16).padStart(64, '0'))
        assertEquals(expectedPublicKeyHex, Signer(privateKey).publicKey.toHexString())
        assertEquals(expectedAddress, Signer.address(privateKey, Network.CosmosMainnet).toString())
        assertEquals(expectedAddress, ThorchainKit.getAddress(seed, Network.CosmosMainnet).toString())
    }

    @Test
    fun addressValidation_cosmosPrefixAndRejections() {
        val parsed = Address.fromString(expectedAddress, Network.CosmosMainnet)
        assertEquals("cosmos", parsed.prefix)
        assertEquals(expectedAddress, parsed.toString())

        // Cross-network addresses must be rejected
        assertThrows(AddressValidationException::class.java) {
            Address.fromString("thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0", Network.CosmosMainnet)
        }
        assertThrows(AddressValidationException::class.java) {
            Address.fromString("maya1gm00vwsfcp48enm4uv9e5dhm37jtd0ye2fs0sl", Network.CosmosMainnet)
        }
        assertThrows(AddressValidationException::class.java) {
            Address.fromString(expectedAddress, Network.Mainnet)
        }
        // Bad checksum
        assertThrows(AddressValidationException::class.java) {
            Address.fromString("cosmos19rl4cm2hmr8afy4kldpxz3fka4jguq0auqdal5", Network.CosmosMainnet)
        }
        // Not bech32
        assertThrows(AddressValidationException::class.java) {
            Address.fromString("0x052ce41952bf6e8ff229d5e589932a56d4ac04ba", Network.CosmosMainnet)
        }
    }

    // -------------------------------------------------------------------------
    // CosmosBankMsgSend protobuf wire format & TxBuilder signing
    // -------------------------------------------------------------------------

    @Test
    fun cosmosBankMsgSend_wireEncodingAndValidation() {
        val any = TxBuilder.cosmosBankMsgSend(fromAddress, toAddress, BigInteger.valueOf(1_000_000), "uatom")

        assertEquals(TxBuilder.TYPE_URL_COSMOS_BANK_MSG_SEND, any.typeUrl)
        // Independently verified protobuf wire bytes (Bech32 strings for fields 1 & 2, Coin for field 3)
        assertEquals(
            "0a2d636f736d6f733139726c34636d32686d7238616679346b6c6470787a33666b61346a6775713061757164616c34" +
                "122d636f736d6f733171717171717171717171717171717171717171717171717171717171717171716e72716c3861" +
                "1a100a057561746f6d120731303030303030",
            any.value.toByteArray().toHexString()
        )

        val decoded = BankTx.MsgSend.parseFrom(any.value)
        assertEquals(expectedAddress, decoded.fromAddress)
        assertEquals(recipientAddress, decoded.toAddress)
        assertEquals(1, decoded.amountCount)
        assertEquals("uatom", decoded.getAmount(0).denom)
        assertEquals("1000000", decoded.getAmount(0).amount)

        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.cosmosBankMsgSend(fromAddress, toAddress, BigInteger.ZERO, "uatom")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.cosmosBankMsgSend(fromAddress, toAddress, BigInteger.valueOf(-1), "uatom")
        }
    }

    @Test
    fun buildSigned_cosmosFeeAndPinnedChainIdVerification() {
        val message = TxBuilder.cosmosBankMsgSend(fromAddress, toAddress, BigInteger.valueOf(1_000_000), "uatom")
        val fee = BigInteger.valueOf(5_000)

        val txRawBytes = TxBuilder.buildSigned(
            messages = listOf(message),
            memo = "cosmos-memo",
            accountNumber = 12345L,
            sequence = 7L,
            chainId = Network.CosmosMainnet.chainId,
            gasLimit = TxBuilder.COSMOS_GAS_LIMIT,
            feeAmount = fee,
            feeDenom = Network.CosmosMainnet.nativeDenom,
            signer = signer
        )

        val txRaw = TxOuterClass.TxRaw.parseFrom(txRawBytes)
        val body = TxOuterClass.TxBody.parseFrom(txRaw.bodyBytes)
        val authInfo = TxOuterClass.AuthInfo.parseFrom(txRaw.authInfoBytes)

        assertEquals("cosmos-memo", body.memo)
        assertEquals(1, body.messagesCount)
        assertEquals("/cosmos.bank.v1beta1.MsgSend", body.getMessages(0).typeUrl)

        assertEquals(200_000L, authInfo.fee.gasLimit)
        assertEquals(1, authInfo.fee.amountCount)
        assertEquals("uatom", authInfo.fee.getAmount(0).denom)
        assertEquals("5000", authInfo.fee.getAmount(0).amount)

        // Verify signature strictly over SignDoc with pinned chainId == "cosmoshub-4"
        val signDoc = TxOuterClass.SignDoc.newBuilder()
            .setBodyBytes(txRaw.bodyBytes)
            .setAuthInfoBytes(txRaw.authInfoBytes)
            .setChainId("cosmoshub-4")
            .setAccountNumber(12345L)
            .build()
        val sig = txRaw.getSignatures(0).toByteArray()
        assertTrue(Secp256k1.get().verify(sig, Utils.sha256(signDoc.toByteArray()), signer.publicKey))

        // Different chainId must NOT verify
        val wrongChainSignDoc = signDoc.toBuilder().setChainId("thorchain-1").build()
        assertFalse(Secp256k1.get().verify(sig, Utils.sha256(wrongChainSignDoc.toByteArray()), signer.publicKey))

        // Zero fee omits AuthInfo.fee.amount
        val zeroFeeTx = TxOuterClass.TxRaw.parseFrom(
            TxBuilder.buildSigned(
                messages = listOf(message),
                memo = "",
                accountNumber = 12345L,
                sequence = 7L,
                chainId = "cosmoshub-4",
                gasLimit = TxBuilder.COSMOS_GAS_LIMIT,
                feeAmount = BigInteger.ZERO,
                feeDenom = "uatom",
                signer = signer
            )
        )
        assertEquals(0, TxOuterClass.AuthInfo.parseFrom(zeroFeeTx.authInfoBytes).fee.amountCount)
    }

    // -------------------------------------------------------------------------
    // TransactionSender on CosmosMainnet (MsgSend with fee, MsgDeposit rejected)
    // -------------------------------------------------------------------------

    @Test
    fun sender_cosmosSend_buildsBankMsgSendWithFeeAndPinnedChainId() {
        var capturedBytes: ByteArray? = null
        val api = object : FakeThornodeApi() {
            override suspend fun account(address: String): AccountResponse =
                AccountResponse(
                    JsonParser.parseString(
                        """
                        {
                          "@type": "/cosmos.auth.v1beta1.BaseAccount",
                          "address": "$expectedAddress",
                          "account_number": "4242",
                          "sequence": "9"
                        }
                        """
                    ).asJsonObject
                )

            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "0.025")))

            override suspend fun broadcast(request: BroadcastRequest): BroadcastResponse {
                broadcastCalls++
                capturedBytes = Base64.getDecoder().decode(request.txBytes)
                val hash = TxBuilder.txHash(capturedBytes!!)
                return BroadcastResponse(TxResponse("0", hash, null, 0, null))
            }
        }

        val sender = TransactionSender(
            address = fromAddress,
            network = Network.CosmosMainnet,
            thornodeApiProvider = cosmosProvider(api),
            confirmationAttempts = 1,
            confirmationDelayMs = 1
        )

        val txHash = runBlocking {
            sender.send(toAddress, BigInteger.valueOf(2_500_000), "uatom", "hi cosmos", signer)
        }

        assertNotNull(capturedBytes)
        assertEquals(TxBuilder.txHash(capturedBytes!!), txHash)
        assertEquals(1, api.broadcastCalls)

        val txRaw = TxOuterClass.TxRaw.parseFrom(capturedBytes!!)
        val body = TxOuterClass.TxBody.parseFrom(txRaw.bodyBytes)
        val authInfo = TxOuterClass.AuthInfo.parseFrom(txRaw.authInfoBytes)

        assertEquals("hi cosmos", body.memo)
        assertEquals("/cosmos.bank.v1beta1.MsgSend", body.getMessages(0).typeUrl)
        val msg = BankTx.MsgSend.parseFrom(body.getMessages(0).value)
        assertEquals(expectedAddress, msg.fromAddress)
        assertEquals(recipientAddress, msg.toAddress)
        assertEquals("uatom", msg.getAmount(0).denom)
        assertEquals("2500000", msg.getAmount(0).amount)

        // 0.025 * 1.5 * 200_000 = 7_500 uatom
        assertEquals(200_000L, authInfo.fee.gasLimit)
        assertEquals(1, authInfo.fee.amountCount)
        assertEquals("uatom", authInfo.fee.getAmount(0).denom)
        assertEquals("7500", authInfo.fee.getAmount(0).amount)

        // Verify signature against pinned "cosmoshub-4" (nodeInfo() was never called!)
        val signDoc = TxOuterClass.SignDoc.newBuilder()
            .setBodyBytes(txRaw.bodyBytes)
            .setAuthInfoBytes(txRaw.authInfoBytes)
            .setChainId("cosmoshub-4")
            .setAccountNumber(4242L)
            .build()
        assertTrue(Secp256k1.get().verify(txRaw.getSignatures(0).toByteArray(), Utils.sha256(signDoc.toByteArray()), signer.publicKey))
    }

    @Test
    fun sender_cosmosDeposit_rejectedImmediatelyWithoutTouchingNetworkOrSigner() {
        val watchSender = TransactionSender(
            address = toAddress, // intentionally mismatched from signer
            network = Network.CosmosMainnet,
            thornodeApiProvider = cosmosProvider(FakeThornodeApi()), // throws on any network call
            confirmationAttempts = 1,
            confirmationDelayMs = 1
        )

        val error = assertThrows(UnsupportedOperationException::class.java) {
            runBlocking {
                watchSender.deposit(Asset("GAIA", "ATOM", "ATOM"), BigInteger.ONE, "memo", signer)
            }
        }
        assertEquals("MsgDeposit is not supported on CosmosMainnet", error.message)
    }

    // -------------------------------------------------------------------------
    // Account unwrapping (vesting accounts, ModuleAccount rejection, address check)
    // -------------------------------------------------------------------------

    @Test
    fun parseAccountInfo_vestingAccountsUnwrappedAndVerified() {
        listOf(
            "/cosmos.vesting.v1beta1.ContinuousVestingAccount",
            "/cosmos.vesting.v1beta1.DelayedVestingAccount",
            "/cosmos.vesting.v1beta1.PeriodicVestingAccount"
        ).forEach { vestingType ->
            val json = JsonParser.parseString(
                """
                {
                  "@type": "$vestingType",
                  "base_vesting_account": {
                    "base_account": {
                      "address": "$expectedAddress",
                      "pub_key": null,
                      "account_number": "777",
                      "sequence": "12"
                    },
                    "original_vesting": [{"denom": "uatom", "amount": "1000000"}],
                    "end_time": "1700000000"
                  },
                  "start_time": "1600000000"
                }
                """
            ).asJsonObject

            val info = ThornodeApiProvider.parseAccountInfo(json, expectedAddress, rejectModuleAccount = true)
            assertEquals(777L, info.accountNumber)
            assertEquals(12L, info.sequence)

            assertThrows(InvalidProviderResponse::class.java) {
                ThornodeApiProvider.parseAccountInfo(json, recipientAddress, rejectModuleAccount = true)
            }
        }
    }

    @Test
    fun fetchAccount_cosmosRejectsModuleAccountAndAddressMismatch() {
        val moduleApi = object : FakeThornodeApi() {
            override suspend fun account(address: String): AccountResponse =
                AccountResponse(
                    JsonParser.parseString(
                        """
                        {
                          "@type": "/cosmos.auth.v1beta1.ModuleAccount",
                          "base_account": {
                            "address": "$expectedAddress",
                            "account_number": "1",
                            "sequence": "0"
                          },
                          "name": "bonded_tokens_pool",
                          "permissions": []
                        }
                        """
                    ).asJsonObject
                )
        }

        assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { cosmosProvider(moduleApi).fetchAccount(fromAddress) }
        }

        val mismatchApi = object : FakeThornodeApi() {
            override suspend fun account(address: String): AccountResponse =
                AccountResponse(
                    JsonParser.parseString(
                        """
                        {
                          "@type": "/cosmos.vesting.v1beta1.ContinuousVestingAccount",
                          "base_vesting_account": {
                            "base_account": {
                              "address": "$recipientAddress",
                              "account_number": "99",
                              "sequence": "3"
                            }
                          }
                        }
                        """
                    ).asJsonObject
                )
        }

        assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { cosmosProvider(mismatchApi).fetchAccount(fromAddress) }
        }
    }

    // -------------------------------------------------------------------------
    // Feemarket fee calculation, clamping, failover, and fallback
    // -------------------------------------------------------------------------

    @Test
    fun feemarketFee_mathFloorCapAndFallback() {
        // Exact math: 0.005 * 1.5 * 200_000 = 1_500
        assertEquals(BigInteger.valueOf(1_500), ThornodeApiProvider.computeCosmosFee("0.005000000000000000"))
        // Ceiling rounding: 0.0050001 * 1.5 * 200_000 = 1500.03 -> 1_501
        assertEquals(BigInteger.valueOf(1_501), ThornodeApiProvider.computeCosmosFee("0.0050001"))
        // Standard price: 0.025 * 1.5 * 200_000 = 7_500
        assertEquals(BigInteger.valueOf(7_500), ThornodeApiProvider.computeCosmosFee("0.025"))
        // Floor clamp: 0.0001 * 1.5 * 200_000 = 30 -> clamped to 1_500
        assertEquals(ThornodeApiProvider.MIN_COSMOS_FEE_UATOM, ThornodeApiProvider.computeCosmosFee("0.0001"))
        assertEquals(ThornodeApiProvider.MIN_COSMOS_FEE_UATOM, ThornodeApiProvider.computeCosmosFee("1e-99999999"))
        // Extreme negative exponent must return floor without BigDecimal scale-overflow ArithmeticException
        assertEquals(ThornodeApiProvider.MIN_COSMOS_FEE_UATOM, ThornodeApiProvider.computeCosmosFee("1e-2147483647"))
        // Exact boundary near 0.5 ATOM cap: 1.666666 * 300_000 = 499_999.8 -> 500_000 (allowed)
        assertEquals(ThornodeApiProvider.MAX_COSMOS_FEE_UATOM, ThornodeApiProvider.computeCosmosFee("1.666666"))
        // Anything above 0.5 ATOM cap is rejected as null (adversarial/malicious gas price -> failover/default)
        assertNull(ThornodeApiProvider.computeCosmosFee("1.666667"))
        assertNull(ThornodeApiProvider.computeCosmosFee("100"))
        assertNull(ThornodeApiProvider.computeCosmosFee("999999"))
        assertNull(ThornodeApiProvider.computeCosmosFee("1e9999999"))
        assertNull(ThornodeApiProvider.computeCosmosFee("1e99999999"))
        // Invalid / non-positive inputs return null (so provider falls back to DEFAULT)
        assertNull(ThornodeApiProvider.computeCosmosFee("0"))
        assertNull(ThornodeApiProvider.computeCosmosFee("-0.01"))
        assertNull(ThornodeApiProvider.computeCosmosFee("NaN"))
        assertNull(ThornodeApiProvider.computeCosmosFee("Infinity"))
        assertNull(ThornodeApiProvider.computeCosmosFee("not-a-number"))
        assertNull(ThornodeApiProvider.computeCosmosFee(null))
    }

    @Test
    fun fetchNativeTxFee_cosmosFallbackOn404AndFailover() {
        val api404 = object : FakeThornodeApi() {
            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                throw httpException(404)
        }
        val apiMissingUatom = object : FakeThornodeApi() {
            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                FeemarketGasPricesResponse(listOf(CoinResponse("ibc/1234", "0.01")))
        }
        val apiIoError = object : FakeThornodeApi() {
            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                throw IOException("timeout")
        }
        val apiValid = object : FakeThornodeApi() {
            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "0.02")))
        }

        // 404 alone -> safe default 5_000 uatom
        assertEquals(
            ThornodeApiProvider.DEFAULT_COSMOS_FEE_UATOM,
            runBlocking { cosmosProvider(api404).fetchNativeTxFee() }
        )
        // Missing uatom -> safe default 5_000 uatom
        assertEquals(
            ThornodeApiProvider.DEFAULT_COSMOS_FEE_UATOM,
            runBlocking { cosmosProvider(apiMissingUatom).fetchNativeTxFee() }
        )
        // Network error -> safe default 5_000 uatom
        assertEquals(
            ThornodeApiProvider.DEFAULT_COSMOS_FEE_UATOM,
            runBlocking { cosmosProvider(apiIoError).fetchNativeTxFee() }
        )
        // Failover from 404 -> valid secondary (0.02 * 1.5 * 200_000 = 6_000)
        assertEquals(
            BigInteger.valueOf(6_000),
            runBlocking { cosmosProvider(api404, apiValid).fetchNativeTxFee() }
        )

        // Malicious huge gas price ("1e9999999" / "100") must NEVER lock onto 0.5 ATOM:
        // fails over to healthy secondary, or falls back to DEFAULT_COSMOS_FEE_UATOM (5_000)
        val apiMaliciousHuge = object : FakeThornodeApi() {
            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "1e9999999")))
        }
        val apiMaliciousHundred = object : FakeThornodeApi() {
            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse =
                FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "100")))
        }
        assertEquals(
            BigInteger.valueOf(6_000),
            runBlocking { cosmosProvider(apiMaliciousHuge, apiValid).fetchNativeTxFee() }
        )
        assertEquals(
            ThornodeApiProvider.DEFAULT_COSMOS_FEE_UATOM,
            runBlocking { cosmosProvider(apiMaliciousHuge, apiMaliciousHundred).fetchNativeTxFee() }
        )
    }

    // -------------------------------------------------------------------------
    // Latest block height & chain_id verification
    // -------------------------------------------------------------------------

    @Test
    fun fetchLastBlockHeight_cosmosVerifiesChainIdAndPositiveHeight() {
        val validApi = object : FakeThornodeApi() {
            override suspend fun latestBlock(): LatestBlockResponse =
                LatestBlockResponse(
                    LatestBlockResponse.Block(
                        LatestBlockResponse.Header(chainId = "cosmoshub-4", height = "24567890")
                    )
                )
        }
        assertEquals(24_567_890L, runBlocking { cosmosProvider(validApi).fetchLastBlockHeight() })

        val wrongChainApi = object : FakeThornodeApi() {
            override suspend fun latestBlock(): LatestBlockResponse =
                LatestBlockResponse(
                    LatestBlockResponse.Block(
                        LatestBlockResponse.Header(chainId = "osmosis-1", height = "24567890")
                    )
                )
        }
        assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { cosmosProvider(wrongChainApi).fetchLastBlockHeight() }
        }

        // Wrong chain fails over to good provider
        assertEquals(24_567_890L, runBlocking { cosmosProvider(wrongChainApi, validApi).fetchLastBlockHeight() })

        val zeroHeightApi = object : FakeThornodeApi() {
            override suspend fun latestBlock(): LatestBlockResponse =
                LatestBlockResponse(
                    LatestBlockResponse.Block(
                        LatestBlockResponse.Header(chainId = "cosmoshub-4", height = "0")
                    )
                )
        }
        assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { cosmosProvider(zeroHeightApi).fetchLastBlockHeight() }
        }
    }

    // -------------------------------------------------------------------------
    // CosmosHistoryProvider parsing, dedup, IBC skipping, pagination, & sync
    // -------------------------------------------------------------------------

    @Test
    fun cosmosHistory_parsesRealMsgSendSuccessFailedMemoAndSkipsIbc() {
        val searchJson = """
            {
              "tx_responses": [
                {
                  "height": "24567890",
                  "txhash": "a1b2c3d4e5f60001",
                  "code": 0,
                  "timestamp": "2026-12-11T03:14:38Z",
                  "tx": {
                    "@type": "/cosmos.tx.v1beta1.Tx",
                    "body": {
                      "messages": [
                        {
                          "@type": "/cosmos.bank.v1beta1.MsgSend",
                          "from_address": "$expectedAddress",
                          "to_address": "$recipientAddress",
                          "amount": [
                            {"denom": "uatom", "amount": "1500000"},
                            {"denom": "ibc/27394FB092D2ECCD56123C74F36E4C1F926001CEADA9CA97EA622B25F41E5EB2", "amount": "999"}
                          ]
                        }
                      ],
                      "memo": "=:THOR.RUNE:thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"
                    }
                  }
                },
                {
                  "height": "24567891",
                  "txhash": "deadbeef0002",
                  "code": 5,
                  "timestamp": "2026-12-11T03:15:00.500Z",
                  "tx": {
                    "@type": "/cosmos.tx.v1beta1.Tx",
                    "body": {
                      "messages": [
                        {
                          "@type": "/cosmos.bank.v1beta1.MsgSend",
                          "from_address": "$expectedAddress",
                          "to_address": "$recipientAddress",
                          "amount": [{"denom": "uatom", "amount": "500000"}]
                        }
                      ],
                      "memo": ""
                    }
                  }
                },
                {
                  "height": "24567892",
                  "txhash": "bbbb0003",
                  "code": 0,
                  "timestamp": "2026-12-11T03:16:00Z",
                  "tx": {
                    "@type": "/cosmos.tx.v1beta1.Tx",
                    "body": {
                      "messages": [
                        {
                          "@type": "/cosmos.staking.v1beta1.MsgDelegate",
                          "delegator_address": "$expectedAddress",
                          "validator_address": "cosmosvaloper1xxx",
                          "amount": {"denom": "uatom", "amount": "1000000"}
                        }
                      ],
                      "memo": "stake"
                    }
                  }
                },
                {
                  "height": "24567893",
                  "txhash": "cccc0004",
                  "code": 0,
                  "timestamp": "2026-12-11T03:17:00Z",
                  "tx": {
                    "@type": "/cosmos.tx.v1beta1.Tx",
                    "body": {
                      "messages": [
                        {
                          "@type": "/cosmos.bank.v1beta1.MsgSend",
                          "from_address": "$expectedAddress",
                          "to_address": "$recipientAddress",
                          "amount": [
                            {"denom": "ibc/27394FB092D2ECCD56123C74F36E4C1F926001CEADA9CA97EA622B25F41E5EB2", "amount": "12345"}
                          ]
                        }
                      ],
                      "memo": "ibc-only"
                    }
                  }
                }
              ],
              "total": "4"
            }
        """

        val parsed = Gson().fromJson(searchJson, CosmosTxSearchResponse::class.java)
        val responses = parsed.txResponses!!

        // 1. Success MsgSend with memo + mixed IBC coin (IBC ignored, uatom mapped to GAIA.ATOM)
        val tx1 = CosmosHistoryProvider.fromCosmosTxResponse(responses[0])!!
        assertEquals("A1B2C3D4E5F60001", tx1.hash)
        assertEquals(24_567_890L, tx1.blockHeight)
        assertEquals(Instant.parse("2026-12-11T03:14:38Z").epochSecond, tx1.timestamp)
        assertEquals("send", tx1.type)
        assertEquals(Transaction.STATUS_SUCCESS, tx1.status)
        assertFalse(tx1.isFailed)
        assertFalse(tx1.isPending)
        assertEquals("=:THOR.RUNE:thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0", tx1.memo)
        assertEquals(1, tx1.incoming.size)
        assertEquals(expectedAddress, tx1.incoming[0].address)
        assertEquals("GAIA.ATOM", tx1.incoming[0].asset)
        assertEquals(BigInteger.valueOf(1_500_000), tx1.incoming[0].amount)
        assertEquals(1, tx1.outgoing.size)
        assertEquals(recipientAddress, tx1.outgoing[0].address)
        assertEquals("GAIA.ATOM", tx1.outgoing[0].asset)
        assertEquals(BigInteger.valueOf(1_500_000), tx1.outgoing[0].amount)

        // 2. Failed MsgSend with empty memo
        val tx2 = CosmosHistoryProvider.fromCosmosTxResponse(responses[1])!!
        assertEquals("DEADBEEF0002", tx2.hash)
        assertEquals(Transaction.STATUS_FAILED, tx2.status)
        assertTrue(tx2.isFailed)
        assertNull(tx2.memo)
        assertEquals(Instant.parse("2026-12-11T03:15:00.500Z").epochSecond, tx2.timestamp)

        // 3. Staking MsgDelegate -> ignored (null)
        assertNull(CosmosHistoryProvider.fromCosmosTxResponse(responses[2]))

        // 4. IBC-only MsgSend -> ignored cleanly without crashing (null)
        assertNull(CosmosHistoryProvider.fromCosmosTxResponse(responses[3]))
    }

    @Test
    fun cosmosHistory_dedupesSelfSendAndPaginatesIndependentlyWithoutOverPaging() {
        val queriedPages = mutableListOf<Pair<String, Int>>()
        val gson = Gson()

        fun msgSendJson(hash: String, height: Long, isoTime: String, from: String, to: String, amount: Long) =
            """
            {
              "height": "$height",
              "txhash": "$hash",
              "code": 0,
              "timestamp": "$isoTime",
              "tx": {
                "body": {
                  "messages": [
                    {
                      "@type": "/cosmos.bank.v1beta1.MsgSend",
                      "from_address": "$from",
                      "to_address": "$to",
                      "amount": [{"denom": "uatom", "amount": "$amount"}]
                    }
                  ],
                  "memo": ""
                }
              }
            }
            """

        // recv has 2 pages (total=60, limit=50 -> page 1 + page 2)
        // sent has 1 page (total=1) containing a self-send whose hash differs only in case!
        val api = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                queriedPages.add(query to page)
                return when {
                    query.startsWith("transfer.recipient=") && page == 1 -> gson.fromJson(
                        """
                        {
                          "tx_responses": [
                            ${msgSendJson("selfhash001", 105, "2026-12-11T05:00:00Z", expectedAddress, expectedAddress, 100)},
                            ${msgSendJson("RECVHASH002", 104, "2026-12-11T04:00:00Z", recipientAddress, expectedAddress, 200)}
                          ],
                          "total": "60"
                        }
                        """,
                        CosmosTxSearchResponse::class.java
                    )
                    query.startsWith("transfer.recipient=") && page == 2 -> gson.fromJson(
                        """
                        {
                          "tx_responses": [
                            ${msgSendJson("RECVHASH003", 101, "2026-12-11T01:00:00Z", recipientAddress, expectedAddress, 300)}
                          ],
                          "total": "60"
                        }
                        """,
                        CosmosTxSearchResponse::class.java
                    )
                    query.startsWith("message.sender=") && page == 1 -> gson.fromJson(
                        """
                        {
                          "tx_responses": [
                            ${msgSendJson("SELFHASH001", 105, "2026-12-11T05:00:00Z", expectedAddress, expectedAddress, 100)}
                          ],
                          "total": "1"
                        }
                        """,
                        CosmosTxSearchResponse::class.java
                    )
                    else -> throw AssertionError("Unexpected query/page: $query page=$page")
                }
            }
        }

        val storage = InMemorySyncerStorage()
        val syncer = TransactionSyncer(expectedAddress, CosmosHistoryProvider(cosmosProvider(api)), storage)

        runBlocking { syncer.sync() }

        assertTrue(syncer.syncState is SyncState.Synced)
        // SELFHASH001 was deduplicated across recv+sent; RECVHASH003 on recv page 2 was fetched;
        // message.sender was NOT queried on page 2!
        assertEquals(setOf("SELFHASH001", "RECVHASH002", "RECVHASH003"), storage.transactions.keys)
        assertEquals(
            listOf(
                "transfer.recipient='$expectedAddress'" to 1,
                "message.sender='$expectedAddress'" to 1,
                "transfer.recipient='$expectedAddress'" to 2
            ),
            queriedPages
        )
        assertNull(storage.backfillToken)
        assertEquals(Instant.parse("2026-12-11T05:00:00Z").epochSecond, storage.syncTimestamp)
    }

    @Test
    fun cosmosHistory_multiStreamWatermarkDoesNotStopEarlyWhenOneStreamIsOld() {
        val gson = Gson()
        fun txJson(hash: String, height: Long, isoTime: String, from: String, to: String) =
            """
            {
              "height": "$height",
              "txhash": "$hash",
              "code": 0,
              "timestamp": "$isoTime",
              "tx": {
                "body": {
                  "messages": [
                    {
                      "@type": "/cosmos.bank.v1beta1.MsgSend",
                      "from_address": "$from",
                      "to_address": "$to",
                      "amount": [{"denom": "uatom", "amount": "1000"}]
                    }
                  ],
                  "memo": ""
                }
              }
            }
            """

        // Last synced at 02:00:00Z.
        // Outgoing stream only has an old tx at 01:00:00Z (<= watermark).
        // Incoming stream has page 1 at 04:00:00Z (> watermark) and page 2 at 03:00:00Z (> watermark!).
        // Syncer MUST still fetch incoming page 2 instead of stopping because outgoing was old!
        val api = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                return when {
                    query.startsWith("transfer.recipient=") && page == 1 -> gson.fromJson(
                        """{"tx_responses": [${txJson("RECV_NEW_1", 200, "2026-12-11T04:00:00Z", recipientAddress, expectedAddress)}], "total": "60"}""",
                        CosmosTxSearchResponse::class.java
                    )
                    query.startsWith("transfer.recipient=") && page == 2 -> gson.fromJson(
                        """{"tx_responses": [${txJson("RECV_NEW_2", 150, "2026-12-11T03:00:00Z", recipientAddress, expectedAddress)}], "total": "60"}""",
                        CosmosTxSearchResponse::class.java
                    )
                    query.startsWith("message.sender=") && page == 1 -> gson.fromJson(
                        """{"tx_responses": [${txJson("SENT_OLD", 50, "2026-12-11T01:00:00Z", expectedAddress, recipientAddress)}], "total": "1"}""",
                        CosmosTxSearchResponse::class.java
                    )
                    else -> throw AssertionError("Unexpected query/page: $query page=$page")
                }
            }
        }

        val storage = InMemorySyncerStorage().apply {
            syncTimestamp = Instant.parse("2026-12-11T02:00:00Z").epochSecond
        }
        val syncer = TransactionSyncer(expectedAddress, CosmosHistoryProvider(cosmosProvider(api)), storage)

        runBlocking { syncer.sync() }

        assertTrue(syncer.syncState is SyncState.Synced)
        assertTrue(storage.transactions.containsKey("RECV_NEW_1"))
        assertTrue(storage.transactions.containsKey("RECV_NEW_2"))
        assertTrue(storage.transactions.containsKey("SENT_OLD"))
    }

    @Test
    fun cosmosHistory_parallelTxsFallbackAndOutOfRangePage400TerminatesCleanly() {
        val gson = Gson()
        val api = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                if (page > 1) {
                    throw httpException(
                        400,
                        """{"code":3,"message":"page should be within [1, 1] range, given 2"}"""
                    )
                }
                if (query.startsWith("message.sender=")) {
                    return CosmosTxSearchResponse(txResponses = emptyList(), total = "0")
                }
                // tx body only in parallel `txs` array; total reported as "0" while count == limit
                return gson.fromJson(
                    """
                    {
                      "txs": [
                        {
                          "body": {
                            "messages": [
                              {
                                "@type": "/cosmos.bank.v1beta1.MsgSend",
                                "from_address": "$recipientAddress",
                                "to_address": "$expectedAddress",
                                "amount": [{"denom": "uatom", "amount": "42000"}]
                              }
                            ],
                            "memo": "parallel-tx"
                          }
                        }
                      ],
                      "tx_responses": [
                        {
                          "height": "24567900",
                          "txhash": "abcd1234",
                          "code": 0,
                          "timestamp": "2026-12-11T06:00:00Z"
                        }
                      ],
                      "total": "0"
                    }
                    """,
                    CosmosTxSearchResponse::class.java
                )
            }
        }

        val provider = CosmosHistoryProvider(cosmosProvider(api))
        val page1 = runBlocking { provider.fetchTransactions(expectedAddress, limit = 1, nextPageToken = null) }
        assertEquals(1, page1.transactions.size)
        assertEquals("ABCD1234", page1.transactions[0].hash)
        assertEquals("parallel-tx", page1.transactions[0].memo)
        assertEquals(BigInteger.valueOf(42_000), page1.transactions[0].outgoing[0].amount)
        assertNotNull(page1.nextPageToken)

        // Page 2 receives HTTP 400 from CometBFT -> terminates cleanly instead of looping/failing
        val page2 = runBlocking { provider.fetchTransactions(expectedAddress, limit = 1, nextPageToken = page1.nextPageToken) }
        assertTrue(page2.transactions.isEmpty())
        assertNull(page2.nextPageToken)
    }

    @Test
    fun fetchCosmosTransactions_queriesBothRecipientAndSenderDescending() {
        val calls = mutableListOf<Triple<String, Int, String>>()
        val api = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                calls.add(Triple(query, page, orderBy))
                return CosmosTxSearchResponse(txResponses = emptyList(), total = "0")
            }
        }

        runBlocking { cosmosProvider(api).fetchCosmosTransactions(expectedAddress, limit = 25, page = 2) }

        assertEquals(
            listOf(
                Triple("transfer.recipient='$expectedAddress'", 2, "ORDER_BY_DESC"),
                Triple("message.sender='$expectedAddress'", 2, "ORDER_BY_DESC")
            ),
            calls
        )
    }

    // -------------------------------------------------------------------------
    // Security & correctness audit regression tests
    // -------------------------------------------------------------------------

    @Test
    fun sender_cosmosSend_usesPinnedFeeAmountWithoutRefetchingAndRejectsOutOfRangeFee() {
        var capturedBytes: ByteArray? = null
        var feemarketCalls = 0
        val api = object : FakeThornodeApi() {
            override suspend fun account(address: String): AccountResponse =
                AccountResponse(
                    JsonParser.parseString(
                        """
                        {
                          "@type": "/cosmos.auth.v1beta1.BaseAccount",
                          "address": "$expectedAddress",
                          "account_number": "4242",
                          "sequence": "9"
                        }
                        """
                    ).asJsonObject
                )

            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse {
                feemarketCalls++
                return FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "0.5")))
            }

            override suspend fun broadcast(request: BroadcastRequest): BroadcastResponse {
                capturedBytes = Base64.getDecoder().decode(request.txBytes)
                return BroadcastResponse(TxResponse("0", TxBuilder.txHash(capturedBytes!!), null, 0, null))
            }
        }

        val sender = TransactionSender(
            address = fromAddress,
            network = Network.CosmosMainnet,
            thornodeApiProvider = cosmosProvider(api),
            confirmationAttempts = 1,
            confirmationDelayMs = 1
        )

        val approvedFee = BigInteger.valueOf(6_250)
        runBlocking {
            sender.send(toAddress, BigInteger.valueOf(1_000_000), "uatom", "pinned-fee", signer, feeAmount = approvedFee)
        }

        assertEquals(0, feemarketCalls)
        val authInfo = TxOuterClass.AuthInfo.parseFrom(TxOuterClass.TxRaw.parseFrom(capturedBytes!!).authInfoBytes)
        assertEquals("6250", authInfo.fee.getAmount(0).amount)

        // Below minimum or above maximum fee is rejected before hitting the network
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                sender.send(toAddress, BigInteger.valueOf(1_000_000), "uatom", null, signer, feeAmount = BigInteger.valueOf(1_499))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                sender.send(toAddress, BigInteger.valueOf(1_000_000), "uatom", null, signer, feeAmount = BigInteger.valueOf(500_001))
            }
        }
    }

    @Test
    fun parseAccountInfo_rejectsNegativeAndNonCanonicalNumbersAndEnforcesCosmosAllowlist() {
        // AccountInfo & TxBuilder direct invariants
        assertThrows(IllegalArgumentException::class.java) { AccountInfo(-1L, 0L) }
        assertThrows(IllegalArgumentException::class.java) { AccountInfo(0L, -1L) }
        val msg = TxBuilder.cosmosBankMsgSend(fromAddress, toAddress, BigInteger.ONE, "uatom")
        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.buildSigned(listOf(msg), "", -1L, 0L, "cosmoshub-4", TxBuilder.COSMOS_GAS_LIMIT, BigInteger.valueOf(5_000), "uatom", signer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.buildSigned(listOf(msg), "", 1L, -1L, "cosmoshub-4", TxBuilder.COSMOS_GAS_LIMIT, BigInteger.valueOf(5_000), "uatom", signer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.buildSigned(listOf(msg), "", 1L, 0L, "cosmoshub-4", 0L, BigInteger.valueOf(5_000), "uatom", signer)
        }

        // Non-canonical account_number / sequence values must throw InvalidProviderResponse
        listOf("-1", "+1", "01", " 1", "1 ", "", "00").forEach { bad ->
            val badAccNum = JsonParser.parseString(
                """{"@type":"/cosmos.auth.v1beta1.BaseAccount","address":"$expectedAddress","account_number":"$bad","sequence":"0"}"""
            ).asJsonObject
            assertThrows(InvalidProviderResponse::class.java) {
                ThornodeApiProvider.parseAccountInfo(badAccNum, expectedAddress, rejectModuleAccount = true)
            }

            val badSeq = JsonParser.parseString(
                """{"@type":"/cosmos.auth.v1beta1.BaseAccount","address":"$expectedAddress","account_number":"0","sequence":"$bad"}"""
            ).asJsonObject
            assertThrows(InvalidProviderResponse::class.java) {
                ThornodeApiProvider.parseAccountInfo(badSeq, expectedAddress, rejectModuleAccount = true)
            }
        }

        // BaseVestingAccount & PermanentLockedAccount are allowlisted
        val baseVesting = JsonParser.parseString(
            """
            {
              "@type": "/cosmos.vesting.v1beta1.BaseVestingAccount",
              "base_account": {"address": "$expectedAddress", "account_number": "0", "sequence": "5"}
            }
            """
        ).asJsonObject
        val baseVestingInfo = ThornodeApiProvider.parseAccountInfo(baseVesting, expectedAddress, rejectModuleAccount = true)
        assertEquals(0L, baseVestingInfo.accountNumber)
        assertEquals(5L, baseVestingInfo.sequence)

        val permanentLocked = JsonParser.parseString(
            """
            {
              "@type": "/cosmos.vesting.v1beta1.PermanentLockedAccount",
              "base_vesting_account": {
                "base_account": {"address": "$expectedAddress", "account_number": "10", "sequence": "2"}
              }
            }
            """
        ).asJsonObject
        val lockedInfo = ThornodeApiProvider.parseAccountInfo(permanentLocked, expectedAddress, rejectModuleAccount = true)
        assertEquals(10L, lockedInfo.accountNumber)
        assertEquals(2L, lockedInfo.sequence)

        // InterchainAccount, empty/whitespace @type, or unknown types throw InvalidProviderResponse and fail over
        listOf(
            "/ibc.applications.interchain_accounts.v1.InterchainAccount",
            "/cosmos.auth.v1beta1.ModuleAccount",
            "",
            "   ",
            "/evil.FakeBaseAccount"
        ).forEach { forbiddenType ->
            val json = JsonParser.parseString(
                """
                {
                  "@type": "$forbiddenType",
                  "base_account": {"address": "$expectedAddress", "account_number": "1", "sequence": "0"},
                  "address": "$expectedAddress",
                  "account_number": "1",
                  "sequence": "0"
                }
                """
            ).asJsonObject
            assertThrows(InvalidProviderResponse::class.java) {
                ThornodeApiProvider.parseAccountInfo(json, expectedAddress, rejectModuleAccount = true)
            }
        }

        // Failover when primary returns InterchainAccount and secondary returns BaseAccount
        val icaApi = object : FakeThornodeApi() {
            override suspend fun account(address: String): AccountResponse =
                AccountResponse(
                    JsonParser.parseString(
                        """
                        {
                          "@type": "/ibc.applications.interchain_accounts.v1.InterchainAccount",
                          "base_account": {"address": "$expectedAddress", "account_number": "1", "sequence": "0"}
                        }
                        """
                    ).asJsonObject
                )
        }
        val healthyApi = object : FakeThornodeApi() {
            override suspend fun account(address: String): AccountResponse =
                AccountResponse(
                    JsonParser.parseString(
                        """
                        {
                          "@type": "/cosmos.auth.v1beta1.BaseAccount",
                          "address": "$expectedAddress",
                          "account_number": "42",
                          "sequence": "3"
                        }
                        """
                    ).asJsonObject
                )
        }
        val accountInfo = runBlocking { cosmosProvider(icaApi, healthyApi).fetchAccount(fromAddress) }!!
        assertEquals(42L, accountInfo.accountNumber)
        assertEquals(3L, accountInfo.sequence)
    }

    @Test
    fun crossChainAddressPrefixIsolation_enforcedInTransactionSenderAndTxBuilder() {
        val thorAddress = Address.fromString("thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0", Network.Mainnet)

        // TransactionSender.init rejects mismatched sender prefix
        assertThrows(IllegalArgumentException::class.java) {
            TransactionSender(thorAddress, Network.CosmosMainnet, cosmosProvider(FakeThornodeApi()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TransactionSender(fromAddress, Network.Mainnet, ThornodeApiProvider(listOf(FakeThornodeApi())))
        }

        // TransactionSender.send rejects mismatched destination prefix
        val cosmosSender = TransactionSender(fromAddress, Network.CosmosMainnet, cosmosProvider(FakeThornodeApi()))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { cosmosSender.send(thorAddress, BigInteger.ONE, "uatom", null, signer) }
        }

        // TxBuilder rejects mismatched from/to prefixes
        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.cosmosBankMsgSend(fromAddress, thorAddress, BigInteger.ONE, "uatom")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TxBuilder.msgSend(thorAddress, fromAddress, BigInteger.ONE, "rune")
        }
    }

    @Test
    fun failover_handlesMalformedEmptyHistoryResponseHttp429EpochZeroAndFallbackTxBody() {
        val gson = Gson()
        val validTxJson = """
            {
              "height": "24567890",
              "txhash": "beef1234",
              "code": 0,
              "timestamp": "2026-12-11T08:00:00Z",
              "tx": {
                "body": {
                  "messages": [
                    {
                      "@type": "/cosmos.bank.v1beta1.MsgSend",
                      "from_address": "$recipientAddress",
                      "to_address": "$expectedAddress",
                      "amount": [{"denom": "uatom", "amount": "9000"}]
                    }
                  ],
                  "memo": "recovered"
                }
              }
            }
        """

        // 1. Malformed empty `{}` LCD history response fails over to second healthy endpoint
        val emptyResponseApi = object : FakeThornodeApi() {
            override suspend fun searchTransactions(query: String, limit: Int, page: Int, orderBy: String): CosmosTxSearchResponse =
                gson.fromJson("{}", CosmosTxSearchResponse::class.java)
        }
        val healthyHistoryApi = object : FakeThornodeApi() {
            override suspend fun searchTransactions(query: String, limit: Int, page: Int, orderBy: String): CosmosTxSearchResponse {
                if (query.startsWith("message.sender=")) {
                    return CosmosTxSearchResponse(txResponses = emptyList(), total = "0")
                }
                return gson.fromJson("""{"tx_responses": [$validTxJson], "total": "1"}""", CosmosTxSearchResponse::class.java)
            }
        }
        val recoveredPage = runBlocking {
            CosmosHistoryProvider(cosmosProvider(emptyResponseApi, healthyHistoryApi))
                .fetchTransactions(expectedAddress, limit = 50, nextPageToken = null)
        }
        assertEquals(1, recoveredPage.transactions.size)
        assertEquals("BEEF1234", recoveredPage.transactions[0].hash)

        // 2. HTTP 429 fails over to healthy secondary across both balances and history
        val rateLimitedApi = object : FakeThornodeApi() {
            override suspend fun balances(address: String, limit: Int): BalancesResponse = throw httpException(429)
            override suspend fun searchTransactions(query: String, limit: Int, page: Int, orderBy: String): CosmosTxSearchResponse =
                throw httpException(429)
        }
        val healthyBalanceApi = object : FakeThornodeApi() {
            override suspend fun balances(address: String, limit: Int): BalancesResponse =
                BalancesResponse(listOf(CoinResponse("uatom", "12345")))
        }
        val balances = runBlocking { cosmosProvider(rateLimitedApi, healthyBalanceApi).fetchBalances(fromAddress) }
        assertEquals(BigInteger.valueOf(12345), balances.single().amount)

        val pageAfter429 = runBlocking {
            CosmosHistoryProvider(cosmosProvider(rateLimitedApi, healthyHistoryApi))
                .fetchTransactions(expectedAddress, limit = 50, nextPageToken = null)
        }
        assertEquals(1, pageAfter429.transactions.size)

        // 3. Epoch-zero / negative timestamp is rejected and fails over to healthy endpoint
        val epochZeroTx = gson.fromJson(
            """{"height":"100","txhash":"bad0001","code":0,"timestamp":"1970-01-01T00:00:00Z"}""",
            CosmosTxResponse::class.java
        )
        assertThrows(InvalidProviderResponse::class.java) {
            CosmosHistoryProvider.fromCosmosTxResponse(epochZeroTx)
        }
        val epochZeroApi = object : FakeThornodeApi() {
            override suspend fun searchTransactions(query: String, limit: Int, page: Int, orderBy: String): CosmosTxSearchResponse =
                CosmosTxSearchResponse(txResponses = listOf(epochZeroTx), total = "1")
            override suspend fun transaction(hash: String): TxByHashResponse =
                TxByHashResponse(TxResponse("100", hash, null, 0, null, "1970-01-01T00:00:00Z", null))
        }
        val healthyHashApi = object : FakeThornodeApi() {
            override suspend fun transaction(hash: String): TxByHashResponse =
                gson.fromJson("""{"tx_response": $validTxJson}""", TxByHashResponse::class.java)
        }
        val pageAfterEpochZero = runBlocking {
            CosmosHistoryProvider(cosmosProvider(epochZeroApi, healthyHistoryApi))
                .fetchTransactions(expectedAddress, limit = 50, nextPageToken = null)
        }
        assertEquals("BEEF1234", pageAfterEpochZero.transactions.single().hash)

        val byHashRecovered = runBlocking {
            CosmosHistoryProvider(cosmosProvider(epochZeroApi, healthyHashApi))
                .fetchTransactionsByHash(expectedAddress, "BEEF1234")
        }
        assertEquals("BEEF1234", byHashRecovered.single().hash)

        // 4. Empty `tx: {}` object on txResponse must not shadow `fallbackTx.body`
        val fallbackTx = gson.fromJson(
            """
            {
              "body": {
                "messages": [
                  {
                    "@type": "/cosmos.bank.v1beta1.MsgSend",
                    "from_address": "$recipientAddress",
                    "to_address": "$expectedAddress",
                    "amount": [{"denom": "uatom", "amount": "7777"}]
                  }
                ],
                "memo": "from-fallback"
              }
            }
            """,
            CosmosTx::class.java
        )
        val emptyTxObjResponse = CosmosTxResponse(
            height = "24567901",
            txhash = "cafe0001",
            code = 0,
            timestamp = "2026-12-11T08:05:00Z",
            tx = CosmosTx(body = null)
        )
        val parsedFallback = CosmosHistoryProvider.fromCosmosTxResponse(emptyTxObjResponse, fallbackTx)!!
        assertEquals("CAFE0001", parsedFallback.hash)
        assertEquals("from-fallback", parsedFallback.memo)
        assertEquals(BigInteger.valueOf(7777), parsedFallback.outgoing.single().amount)

        // 5. Quote injection & invalid addresses rejected before interpolating query
        val historyProvider = CosmosHistoryProvider(cosmosProvider(FakeThornodeApi()))
        listOf(
            "$expectedAddress' OR tx.height>0",
            "cosmos1'bad",
            "cosmos1\nbad",
            "not-a-bech32-address",
            ""
        ).forEach { injected ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { historyProvider.fetchTransactions(injected, limit = 50, nextPageToken = null) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { cosmosProvider(FakeThornodeApi()).fetchCosmosTransactions(injected) }
            }
        }
    }

    @Test
    fun wrongChainEndpoint_excludedFromAllSubsequentHubCallsAndThrowsWhenAllRejected() {
        var wrongLatestBlockCalls = 0
        var wrongBalancesCalls = 0
        var wrongAccountCalls = 0
        var wrongSearchCalls = 0
        var wrongFeeCalls = 0
        var wrongBroadcastCalls = 0

        val wrongChainApi = object : FakeThornodeApi() {
            override suspend fun latestBlock(): LatestBlockResponse {
                wrongLatestBlockCalls++
                return LatestBlockResponse(
                    LatestBlockResponse.Block(
                        LatestBlockResponse.Header(chainId = "osmosis-1", height = "24567890")
                    )
                )
            }

            override suspend fun balances(address: String, limit: Int): BalancesResponse {
                wrongBalancesCalls++
                return BalancesResponse(listOf(CoinResponse("uatom", "999999999")))
            }

            override suspend fun account(address: String): AccountResponse {
                wrongAccountCalls++
                return AccountResponse(
                    JsonParser.parseString(
                        """{"@type":"/cosmos.auth.v1beta1.BaseAccount","address":"$expectedAddress","account_number":"999","sequence":"999"}"""
                    ).asJsonObject
                )
            }

            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                wrongSearchCalls++
                return CosmosTxSearchResponse(txResponses = emptyList(), total = "0")
            }

            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse {
                wrongFeeCalls++
                return FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "1.0")))
            }

            override suspend fun broadcast(request: BroadcastRequest): BroadcastResponse {
                wrongBroadcastCalls++
                val raw = Base64.getDecoder().decode(request.txBytes)
                return BroadcastResponse(TxResponse("0", TxBuilder.txHash(raw), null, 0, null))
            }
        }

        var goodBalancesCalls = 0
        var goodAccountCalls = 0
        var goodSearchCalls = 0
        var goodFeeCalls = 0
        var goodBroadcastCalls = 0

        val healthyApi = object : FakeThornodeApi() {
            override suspend fun latestBlock(): LatestBlockResponse =
                LatestBlockResponse(
                    LatestBlockResponse.Block(
                        LatestBlockResponse.Header(chainId = "cosmoshub-4", height = "24567890")
                    )
                )

            override suspend fun balances(address: String, limit: Int): BalancesResponse {
                goodBalancesCalls++
                return BalancesResponse(listOf(CoinResponse("uatom", "42000")))
            }

            override suspend fun account(address: String): AccountResponse {
                goodAccountCalls++
                return AccountResponse(
                    JsonParser.parseString(
                        """{"@type":"/cosmos.auth.v1beta1.BaseAccount","address":"$expectedAddress","account_number":"42","sequence":"7"}"""
                    ).asJsonObject
                )
            }

            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                goodSearchCalls++
                return CosmosTxSearchResponse(txResponses = emptyList(), total = "0")
            }

            override suspend fun feemarketGasPrices(): FeemarketGasPricesResponse {
                goodFeeCalls++
                return FeemarketGasPricesResponse(listOf(CoinResponse("uatom", "0.02")))
            }

            override suspend fun broadcast(request: BroadcastRequest): BroadcastResponse {
                goodBroadcastCalls++
                val raw = Base64.getDecoder().decode(request.txBytes)
                return BroadcastResponse(TxResponse("0", TxBuilder.txHash(raw), null, 0, null))
            }
        }

        val provider = cosmosProvider(wrongChainApi, healthyApi)

        // First latestBlock catches wrongChainApi and fails over to healthyApi
        assertEquals(24_567_890L, runBlocking { provider.fetchLastBlockHeight() })
        assertEquals(1, wrongLatestBlockCalls)

        // All subsequent calls must bypass wrongChainApi completely and go straight to healthyApi
        val balances = runBlocking { provider.fetchBalances(fromAddress) }
        assertEquals(BigInteger.valueOf(42_000), balances.single().amount)
        val account = runBlocking { provider.fetchAccount(fromAddress) }!!
        assertEquals(42L, account.accountNumber)
        runBlocking { provider.searchCosmosTransactions("transfer.recipient='$expectedAddress'") }
        assertEquals(BigInteger.valueOf(6_000), runBlocking { provider.fetchNativeTxFee() })
        val txRaw = byteArrayOf(1, 2, 3, 4)
        assertEquals(TxBuilder.txHash(txRaw), runBlocking { provider.broadcast(txRaw) })

        assertEquals(0, wrongBalancesCalls)
        assertEquals(0, wrongAccountCalls)
        assertEquals(0, wrongSearchCalls)
        assertEquals(0, wrongFeeCalls)
        assertEquals(0, wrongBroadcastCalls)
        assertEquals(1, goodBalancesCalls)
        assertEquals(1, goodAccountCalls)
        assertEquals(1, goodSearchCalls)
        assertEquals(1, goodFeeCalls)
        assertEquals(1, goodBroadcastCalls)

        // fetchChainId also excludes mismatched endpoint on standard Cosmos
        var wrongNodeInfoCalls = 0
        val wrongNodeInfoApi = object : FakeThornodeApi() {
            override suspend fun nodeInfo(): NodeInfoResponse {
                wrongNodeInfoCalls++
                return NodeInfoResponse(NodeInfoResponse.DefaultNodeInfo(network = "juno-1"))
            }
        }
        val goodNodeInfoApi = object : FakeThornodeApi() {
            override suspend fun nodeInfo(): NodeInfoResponse =
                NodeInfoResponse(NodeInfoResponse.DefaultNodeInfo(network = "cosmoshub-4"))
        }
        val nodeInfoProvider = cosmosProvider(wrongNodeInfoApi, goodNodeInfoApi)
        assertEquals("cosmoshub-4", runBlocking { nodeInfoProvider.fetchChainId() })
        assertEquals("cosmoshub-4", runBlocking { nodeInfoProvider.fetchChainId() })
        assertEquals(1, wrongNodeInfoCalls)

        // When ALL endpoints are rejected, every subsequent Hub call throws InvalidProviderResponse
        var soloWrongCalls = 0
        val soloWrongApi = object : FakeThornodeApi() {
            override suspend fun latestBlock(): LatestBlockResponse {
                soloWrongCalls++
                return LatestBlockResponse(
                    LatestBlockResponse.Block(
                        LatestBlockResponse.Header(chainId = "osmosis-1", height = "100")
                    )
                )
            }
        }
        val soloProvider = cosmosProvider(soloWrongApi)
        assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { soloProvider.fetchLastBlockHeight() }
        }
        assertEquals(1, soloWrongCalls)

        val balancesErr = assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { soloProvider.fetchBalances(fromAddress) }
        }
        assertEquals("All providers rejected due to chain_id mismatch", balancesErr.message)
        val feeErr = assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { soloProvider.fetchNativeTxFee() }
        }
        assertEquals("All providers rejected due to chain_id mismatch", feeErr.message)
        val broadcastErr = assertThrows(InvalidProviderResponse::class.java) {
            runBlocking { soloProvider.broadcast(txRaw) }
        }
        assertEquals("All providers rejected due to chain_id mismatch", broadcastErr.message)
        assertEquals(1, soloWrongCalls)
    }

    @Test
    fun cosmosHistory_http400OutOfRangeExhaustsOnlyExplicitCometBftErrorAndRethrowsGeneric400() {
        // 1. Explicit CometBFT out-of-range page error on page > 1 exhausts stream cleanly
        val outOfRangeApi = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                throw httpException(
                    400,
                    """{"code":3,"message":"page should be within [1, 2] range, given 3"}"""
                )
            }
        }
        val exhaustedPage = runBlocking {
            CosmosHistoryProvider(cosmosProvider(outOfRangeApi))
                .fetchTransactions(expectedAddress, limit = 50, nextPageToken = "r:3,s:0")
        }
        assertTrue(exhaustedPage.transactions.isEmpty())
        assertNull(exhaustedPage.nextPageToken)

        // 2. Generic HTTP 400 on page > 1 (gateway / malformed error) MUST throw HttpException
        //    and MUST NOT clear an unfinished backfill cursor
        val generic400Api = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                if (page == 1) {
                    return CosmosTxSearchResponse(txResponses = emptyList(), total = "0")
                }
                throw httpException(400, """{"error":"bad gateway / invalid request"}""")
            }
        }
        val genericErr = assertThrows(HttpException::class.java) {
            runBlocking {
                CosmosHistoryProvider(cosmosProvider(generic400Api))
                    .fetchTransactions(expectedAddress, limit = 50, nextPageToken = "r:2,s:0")
            }
        }
        assertEquals(400, genericErr.code())

        // Verify TransactionSyncer preserves the unfinished backfill cursor on generic 400
        val storage = InMemorySyncerStorage().apply {
            syncTimestamp = Instant.parse("2026-12-11T05:00:00Z").epochSecond
            backfillToken = "r:2,s:0"
        }
        val syncer = TransactionSyncer(expectedAddress, CosmosHistoryProvider(cosmosProvider(generic400Api)), storage)
        runBlocking { syncer.sync() }
        assertTrue(syncer.syncState is SyncState.NotSynced)
        assertEquals("r:2,s:0", storage.backfillToken)

        // 3. Empty-body HTTP 400 on page > 1 is also rethrown (never treated as exhaustion)
        val emptyBody400Api = object : FakeThornodeApi() {
            override suspend fun searchTransactions(
                query: String,
                limit: Int,
                page: Int,
                orderBy: String
            ): CosmosTxSearchResponse {
                throw httpException(400, "")
            }
        }
        assertThrows(HttpException::class.java) {
            runBlocking {
                CosmosHistoryProvider(cosmosProvider(emptyBody400Api))
                    .fetchTransactions(expectedAddress, limit = 50, nextPageToken = "r:2,s:0")
            }
        }
    }

    private class InMemorySyncerStorage : TransactionSyncerStorage {
        val transactions = mutableMapOf<String, Transaction>()
        var syncTimestamp: Long? = null
        var backfillToken: String? = null

        override fun getTransactionSyncTimestamp(): Long? = syncTimestamp
        override fun saveTransactionSyncTimestamp(timestamp: Long) { syncTimestamp = timestamp }
        override fun getBackfillPageToken(): String? = backfillToken
        override fun saveBackfillPageToken(token: String?) { backfillToken = token }
        override fun getPendingTransactions(): List<Transaction> = transactions.values.filter { it.isPending }
        override fun saveTransactions(transactions: List<Transaction>) {
            transactions.forEach { this.transactions[it.hash] = it }
        }
    }
}
