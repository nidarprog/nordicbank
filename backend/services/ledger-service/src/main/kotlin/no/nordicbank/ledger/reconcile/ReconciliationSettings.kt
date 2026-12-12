package no.nordicbank.ledger.reconcile

import java.time.Duration

/**
 * [tokenEndpoint] and [accountServiceUrl] are where the ledger reaches them inside the network.
 * [accountServicePublicUrl] is what goes in the DPoP proof, the URL account-service checks against.
 */
data class ReconciliationSettings(
    val issuer: String,
    val tokenEndpoint: String,
    val clientId: String,
    val accountServiceUrl: String,
    val accountServicePublicUrl: String,
    val interval: Duration,
)
