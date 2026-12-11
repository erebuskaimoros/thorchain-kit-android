package io.horizontalsystems.thorchainkit.network

import io.horizontalsystems.thorchainkit.models.Transaction

data class HistoryPage(
    val transactions: List<Transaction>,
    val nextPageToken: String?,
    val rawCount: Int = transactions.size,
    // Optional multi-stream watermark bound: when non-null, declares the highest timestamp
    // guaranteed to be covered across all underlying streams on this page.
    val coveredThroughTimestamp: Long? = null
)

interface HistoryProvider {

    suspend fun fetchTransactions(
        address: String,
        limit: Int = 50,
        nextPageToken: String? = null
    ): HistoryPage

    suspend fun fetchTransactionsByHash(
        address: String,
        txHash: String
    ): List<Transaction>
}
