package init.generated

/** KSP resolves this by runtime module name. Keep the durable migration identity
 * "payment" so existing databases do not replay V001 or fork their history. */
object FinanceMigrationResources {
    val sources = PaymentMigrationResources.sources
}
