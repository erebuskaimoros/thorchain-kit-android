package io.horizontalsystems.thorchainkit.models

import java.math.BigInteger

data class AccountInfo(
    val accountNumber: Long,
    val sequence: Long
) {
    init {
        require(accountNumber >= 0L) { "Account number must be non-negative: $accountNumber" }
        require(sequence >= 0L) { "Sequence must be non-negative: $sequence" }
    }
}

data class DenomBalance(
    val denom: String,
    val amount: BigInteger
)
