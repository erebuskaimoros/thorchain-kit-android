package io.horizontalsystems.thorchainkit.network

import io.horizontalsystems.thorchainkit.crypto.Bech32
import io.horizontalsystems.thorchainkit.models.AssetResolver
import io.horizontalsystems.thorchainkit.models.CoinTransfer
import io.horizontalsystems.thorchainkit.models.CosmosAssetResolver
import io.horizontalsystems.thorchainkit.models.Transaction
import io.horizontalsystems.thorchainkit.transaction.TxBuilder
import retrofit2.HttpException
import java.math.BigInteger
import java.time.Instant
import java.time.format.DateTimeParseException

// Cosmos Hub transaction history provider backed by standard Cosmos SDK LCD
// `/cosmos/tx/v1beta1/txs` queries (`transfer.recipient` + `message.sender`).
class CosmosHistoryProvider(
    private val thornodeApiProvider: ThornodeApiProvider,
    private val assetResolver: AssetResolver = CosmosAssetResolver
) : HistoryProvider {

    override suspend fun fetchTransactions(
        address: String,
        limit: Int,
        nextPageToken: String?
    ): HistoryPage {
        requireSafeQueryAddress(address)

        val cursor = parseCursor(nextPageToken)
            ?: return HistoryPage(transactions = emptyList(), nextPageToken = null, rawCount = 0)

        val recvResult = if (cursor.recvPage > 0) {
            fetchDirection(
                query = "transfer.recipient='$address'",
                limit = limit,
                page = cursor.recvPage
            )
        } else {
            DirectionPage.EXHAUSTED
        }

        val sentResult = if (cursor.sentPage > 0) {
            fetchDirection(
                query = "message.sender='$address'",
                limit = limit,
                page = cursor.sentPage
            )
        } else {
            DirectionPage.EXHAUSTED
        }

        // Deduplicate by uppercase txhash (e.g. self-transfers match both queries).
        val deduped = LinkedHashMap<String, Transaction>()
        recvResult.transactions.forEach { tx -> deduped.putIfAbsent(tx.hash, tx) }
        sentResult.transactions.forEach { tx -> deduped.putIfAbsent(tx.hash, tx) }

        val merged = deduped.values.sortedWith(
            compareByDescending<Transaction> { it.timestamp }
                .thenByDescending { it.blockHeight }
                .thenBy { it.hash }
        )

        val nextToken = encodeCursor(recvResult.nextPage, sentResult.nextPage)
        val rawCount = recvResult.rawCount + sentResult.rawCount

        // Each stream is ordered newest-first; a stream that still has more pages has
        // covered down to its oldest raw tx timestamp, while an exhausted stream covers
        // all history (0L). The combined watermark bound is the max of both streams.
        val recvCovered = if (recvResult.nextPage == 0) 0L else (recvResult.oldestTimestamp ?: 0L)
        val sentCovered = if (sentResult.nextPage == 0) 0L else (sentResult.oldestTimestamp ?: 0L)
        val coveredThrough = maxOf(recvCovered, sentCovered)

        return HistoryPage(
            transactions = merged,
            nextPageToken = nextToken,
            rawCount = rawCount,
            coveredThroughTimestamp = coveredThrough
        )
    }

    override suspend fun fetchTransactionsByHash(
        address: String,
        txHash: String
    ): List<Transaction> {
        return thornodeApiProvider.fetchTransactionByHashWithTransform(txHash) { response ->
            val txResponse = response.txResponse
                ?: throw InvalidProviderResponse("tx by hash: missing tx_response")
            val cosmosTxResponse = CosmosTxResponse(
                height = txResponse.height,
                txhash = txResponse.txhash,
                code = txResponse.code,
                timestamp = txResponse.timestamp,
                tx = txResponse.tx ?: response.tx
            )
            listOfNotNull(fromCosmosTxResponse(cosmosTxResponse, response.tx, assetResolver))
        } ?: emptyList()
    }

    private suspend fun fetchDirection(
        query: String,
        limit: Int,
        page: Int
    ): DirectionPage {
        return try {
            thornodeApiProvider.searchCosmosTransactionsWithTransform(
                query = query,
                limit = limit,
                page = page,
                orderBy = ORDER_BY_DESC
            ) { response ->
                val txResponses = response.txResponses
                    ?: throw InvalidProviderResponse("cosmos tx search: missing 'tx_responses' field")
                val parallelTxs = response.txs

                val parsed = mutableListOf<Transaction>()
                var oldestTimestamp: Long? = null

                txResponses.forEachIndexed { index, txResponse ->
                    val rawTs = parseTimestamp(txResponse.timestamp)
                    if (oldestTimestamp == null || rawTs < oldestTimestamp!!) {
                        oldestTimestamp = rawTs
                    }

                    fromCosmosTxResponse(txResponse, parallelTxs?.getOrNull(index), assetResolver)
                        ?.let { parsed.add(it) }
                }

                val count = txResponses.size
                val total = listOfNotNull(
                    response.total?.toLongOrNull(),
                    response.pagination?.total?.toLongOrNull()
                ).firstOrNull { it > 0L }
                val hasMore = when {
                    count == 0 -> false
                    total != null -> page.toLong() * limit.toLong() < total
                    else -> count >= limit
                }

                DirectionPage(
                    transactions = parsed,
                    rawCount = count,
                    nextPage = if (hasMore) page + 1 else 0,
                    oldestTimestamp = oldestTimestamp
                )
            }
        } catch (error: HttpException) {
            // CometBFT/Cosmos LCD rejects out-of-range pages (e.g. page > maxPage) with 400.
            // Only treat HTTP 400 past page 1 as exhausted when the error explicitly reports an
            // out-of-range page; rethrow generic 400s so unfinished backfill cursors are preserved.
            if (page > 1 && isOutOfRangePageError(error)) {
                return DirectionPage.EXHAUSTED
            }
            throw error
        }
    }

    internal data class Cursor(val recvPage: Int, val sentPage: Int)

    private data class DirectionPage(
        val transactions: List<Transaction>,
        val rawCount: Int,
        val nextPage: Int,
        val oldestTimestamp: Long?
    ) {
        companion object {
            val EXHAUSTED = DirectionPage(emptyList(), rawCount = 0, nextPage = 0, oldestTimestamp = null)
        }
    }

    companion object {
        private const val ORDER_BY_DESC = "ORDER_BY_DESC"
        private const val TYPE_SEND = "send"

        private val OUT_OF_RANGE_PAGE_INDICATORS = listOf(
            "page should be within",
            "out of range",
            "exceeds",
            "page number",
            "greater than"
        )

        internal fun isOutOfRangePageError(error: HttpException): Boolean {
            if (error.code() != 400) return false
            val bodyText = runCatching {
                val errorBody = error.response()?.errorBody() ?: return@runCatching ""
                val source = errorBody.source()
                source.request(8_192)
                source.buffer.clone().readUtf8()
            }.getOrDefault("")
            val combined = "$bodyText ${error.message().orEmpty()}".lowercase()
            return OUT_OF_RANGE_PAGE_INDICATORS.any { combined.contains(it) }
        }

        internal fun requireSafeQueryAddress(address: String) {
            require(address.isNotEmpty() && address.all { it in 'a'..'z' || it in '0'..'9' }) {
                "Invalid query address: $address"
            }
            try {
                Bech32.decode(address)
            } catch (error: Throwable) {
                throw IllegalArgumentException("Invalid bech32 query address: $address", error)
            }
        }

        internal fun parseCursor(token: String?): Cursor? {
            if (token == null) return Cursor(recvPage = 1, sentPage = 1)
            val parts = token.split(",")
            if (parts.size != 2) return null
            val recv = parts[0].removePrefix("r:").takeIf { parts[0].startsWith("r:") }?.toIntOrNull()
                ?: return null
            val sent = parts[1].removePrefix("s:").takeIf { parts[1].startsWith("s:") }?.toIntOrNull()
                ?: return null
            if (recv < 0 || sent < 0 || (recv == 0 && sent == 0)) return null
            return Cursor(recvPage = recv, sentPage = sent)
        }

        internal fun encodeCursor(recvPage: Int, sentPage: Int): String? {
            if (recvPage <= 0 && sentPage <= 0) return null
            return "r:${recvPage.coerceAtLeast(0)},s:${sentPage.coerceAtLeast(0)}"
        }

        fun fromCosmosTxResponse(
            txResponse: CosmosTxResponse,
            fallbackTx: CosmosTx? = null,
            assetResolver: AssetResolver = CosmosAssetResolver
        ): Transaction? {
            val hash = txResponse.txhash?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
                ?: throw InvalidProviderResponse("cosmos tx: missing txhash")

            val heightString = txResponse.height
                ?: throw InvalidProviderResponse("cosmos tx: missing height")
            val blockHeight = heightString.toLongOrNull()
                ?: throw InvalidProviderResponse("cosmos tx: invalid height: $heightString")

            val timestamp = parseTimestamp(txResponse.timestamp)

            val code = txResponse.code
                ?: throw InvalidProviderResponse("cosmos tx: missing code")
            val status = if (code == 0) Transaction.STATUS_SUCCESS else Transaction.STATUS_FAILED

            val body = txResponse.tx?.body ?: fallbackTx?.body ?: return null
            val messages = body.messages.orEmpty()
            if (messages.isEmpty()) return null

            val incoming = mutableListOf<CoinTransfer>()
            val outgoing = mutableListOf<CoinTransfer>()

            messages.forEach { message ->
                val msgType = message.get("@type")?.takeIf { it.isJsonPrimitive }?.asString
                if (msgType != TxBuilder.TYPE_URL_COSMOS_BANK_MSG_SEND) return@forEach

                val fromAddress = message.get("from_address")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw InvalidProviderResponse("cosmos tx: MsgSend missing from_address")
                val toAddress = message.get("to_address")?.takeIf { it.isJsonPrimitive }?.asString
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw InvalidProviderResponse("cosmos tx: MsgSend missing to_address")
                val amountArray = message.get("amount")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: throw InvalidProviderResponse("cosmos tx: MsgSend missing amount")

                amountArray.forEach { coinElement ->
                    val coinObj = coinElement.takeIf { it.isJsonObject }?.asJsonObject
                        ?: throw InvalidProviderResponse("cosmos tx: MsgSend coin is not an object")
                    val denom = coinObj.get("denom")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: throw InvalidProviderResponse("cosmos tx: MsgSend coin missing denom")
                    val amountString = coinObj.get("amount")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: throw InvalidProviderResponse("cosmos tx: MsgSend coin missing amount")
                    val amount = amountString.toBigIntegerOrNull()
                        ?: throw InvalidProviderResponse("cosmos tx: MsgSend invalid amount: $amountString")
                    if (amount < BigInteger.ZERO) {
                        throw InvalidProviderResponse("cosmos tx: MsgSend negative amount: $amountString")
                    }

                    // Unknown / IBC denoms resolve to null and are ignored cleanly.
                    val asset = assetResolver.assetFor(denom) ?: return@forEach
                    val assetId = asset.toString()

                    // Midgard / Transaction convention: `incoming` holds sender spends,
                    // `outgoing` holds recipient receives.
                    incoming.add(CoinTransfer(address = fromAddress, asset = assetId, amount = amount))
                    outgoing.add(CoinTransfer(address = toAddress, asset = assetId, amount = amount))
                }
            }

            if (incoming.isEmpty() && outgoing.isEmpty()) return null

            return Transaction(
                hash = hash,
                blockHeight = blockHeight,
                timestamp = timestamp,
                type = TYPE_SEND,
                status = status,
                memo = body.memo?.ifEmpty { null },
                incoming = incoming,
                outgoing = outgoing
            )
        }

        private fun parseTimestamp(timestamp: String?): Long {
            val raw = timestamp?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw InvalidProviderResponse("cosmos tx: missing timestamp")
            val epochSecond = try {
                Instant.parse(raw).epochSecond
            } catch (_: DateTimeParseException) {
                throw InvalidProviderResponse("cosmos tx: invalid timestamp: $raw")
            }
            if (epochSecond <= 0L) {
                throw InvalidProviderResponse("cosmos tx: non-positive timestamp: $raw")
            }
            return epochSecond
        }
    }
}
