package no.nordicbank.ledger.reconcile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import no.nordicbank.service.Metrics
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

private val log = LoggerFactory.getLogger("no.nordicbank.ledger.reconcile.ReconciliationJob")

// Gives Keycloak time to fetch the ledger's public key before the first token request.
private const val FIRST_RUN_DELAY_MS = 10_000L

/**
 * Runs the reconciler every [interval]. A run that fails is logged, and the next one tries again. Each run is
 * counted, and the number of mismatches from the last good run is a gauge, so an alert can watch it.
 */
fun CoroutineScope.startReconciliation(reconciler: Reconciler, interval: Duration): Job {
    val mismatches = AtomicReference<Long?>(null)
    val gauge = Metrics.gauge("nordicbank.reconciliation.mismatches", "Accounts that differed in the last run") {
        mismatches.get()
    }
    val job = launch(Dispatchers.IO) {
        delay(FIRST_RUN_DELAY_MS)
        while (isActive) {
            try {
                val run = reconciler.runOnce()
                mismatches.set(run.mismatches.size.toLong())
                Metrics.count("nordicbank.reconciliation.runs", "Reconciliation runs", "result" to "ok")
                log.info("Reconciled {} accounts, {} mismatches", run.accounts, run.mismatches.size)
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                Metrics.count("nordicbank.reconciliation.runs", "Reconciliation runs", "result" to "failed")
                log.warn("Reconciliation failed, trying again in {}: {}", interval, e.toString())
            }
            delay(interval.toMillis())
        }
    }
    job.invokeOnCompletion { gauge.close() }
    return job
}
