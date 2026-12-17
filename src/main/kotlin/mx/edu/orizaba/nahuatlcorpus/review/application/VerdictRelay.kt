package mx.edu.orizaba.nahuatlcorpus.review.application

import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictPublisher
import mx.edu.orizaba.nahuatlcorpus.review.ports.VerdictRelayStore
import mx.edu.orizaba.nahuatlcorpus.review.ports.Transactions
import org.slf4j.LoggerFactory

class VerdictRelay(
    private val outbox: VerdictRelayStore,
    private val publisher: VerdictPublisher,
    private val transactions: Transactions,
    private val batchSize: Int,
) {
    fun publishBatch() {
        var sequences = emptyList<Long>()
        try {
            transactions.run {
                if (!outbox.tryAcquireRelay()) return@run
                val events = outbox.unpublished(batchSize)
                if (events.isEmpty()) return@run
                sequences = events.map { it.seq }
                events.forEach(publisher::publish)
                outbox.markPublished(sequences)
            }
        } catch (_: Exception) {
            log.warn("Outbox batch failed: count={} firstSeq={} lastSeq={}",
                sequences.size, sequences.firstOrNull(), sequences.lastOrNull())
            return
        }
        if (sequences.isNotEmpty()) {
            log.info("Outbox batch published: count={} firstSeq={} lastSeq={}",
                sequences.size, sequences.first(), sequences.last())
        }
    }

    private companion object { val log = LoggerFactory.getLogger(VerdictRelay::class.java) }
}
