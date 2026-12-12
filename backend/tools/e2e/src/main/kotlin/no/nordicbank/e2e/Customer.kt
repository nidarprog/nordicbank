package no.nordicbank.e2e

import no.nordicbank.security.dpop.DpopKey

// A logged-in customer: the access tokens for account-service and the ledger, and the DPoP key they are bound to.
class Customer(val token: String, val key: DpopKey, val ledgerToken: String)
