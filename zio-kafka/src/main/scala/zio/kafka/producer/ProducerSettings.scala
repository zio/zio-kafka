package zio.kafka.producer

import org.apache.kafka.clients.producer.ProducerConfig
import zio._
import zio.kafka.producer.metrics.ProducerMetricsObserver
import zio.kafka.security.KafkaCredentialStore
import zio.metrics.MetricLabel

/**
 * Settings for the [[Producer]].
 *
 * To stay source compatible with future releases, you are recommended to construct the settings as follows:
 * {{{
 * import zio._
 *
 * val settings: ProducerSettings =
 *   ProducerSettings(List("localhost:9092"))
 *     .withLinger(500.millis)
 *     .withCompression(ProducerCompression.Zstd(3))
 * }}}
 *
 * `ProducerSettings()` has these defaults: a `closeTimeout` of 30 seconds, a `sendBufferSize` of 4096, an
 * `authErrorRetrySchedule` of `Schedule.stop`, no Kafka properties, no diagnostics, no metric labels and no custom
 * metrics observer.
 *
 * @see
 *   [[https://zio.dev/zio-kafka/producer/ Producer]]
 */
final case class ProducerSettings(
  closeTimeout: Duration = 30.seconds,
  sendBufferSize: Int = 4096,
  authErrorRetrySchedule: Schedule[Any, Throwable, Any] = Schedule.stop,
  properties: Map[String, AnyRef] = Map.empty,
  diagnostics: Producer.ProducerDiagnostics = Producer.NoDiagnostics,
  metricLabels: Set[MetricLabel] = Set.empty,
  metricsObserver: Option[ProducerMetricsObserver] = None
) {

  /** The properties that are passed to the Kafka producer. Returns the same map as `properties`. */
  def driverSettings: Map[String, AnyRef] = properties

  /** Sets the Kafka property `bootstrap.servers` to the given servers, joined with a comma. */
  def withBootstrapServers(servers: List[String]): ProducerSettings =
    withProperty(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, servers.mkString(","))

  /** Sets the Kafka property `client.id`. */
  def withClientId(clientId: String): ProducerSettings =
    withProperty(ProducerConfig.CLIENT_ID_CONFIG, clientId)

  /**
   * Sets the maximum time to wait for the Kafka producer to close when the producer's scope is closed. The default is
   * 30 seconds.
   */
  def withCloseTimeout(duration: Duration): ProducerSettings =
    copy(closeTimeout = duration)

  /** Sets one Kafka property. A property that was already set with the same key is replaced. */
  def withProperty(key: String, value: AnyRef): ProducerSettings =
    copy(properties = properties + (key -> value))

  /** Sets the given Kafka properties. Properties that were already set with the same key are replaced. */
  def withProperties(kvs: (String, AnyRef)*): ProducerSettings =
    withProperties(kvs.toMap)

  /** Sets the given Kafka properties. Properties that were already set with the same key are replaced. */
  def withProperties(kvs: Map[String, AnyRef]): ProducerSettings =
    copy(properties = properties ++ kvs)

  /**
   * Sets the Kafka properties of the given credential store, for example the TLS key store and trust store. Properties
   * that were already set with the same key are replaced.
   */
  def withCredentials(credentialsStore: KafkaCredentialStore): ProducerSettings =
    withProperties(credentialsStore.properties)

  /**
   * @param lingerDuration
   *   The maximum amount of time a record is allowed to linger in the producer's internal buffer. Higher values allow
   *   for better batching (especially important when compression is used), lower values reduce latency and memory
   *   usage.
   */
  def withLinger(lingerDuration: Duration): ProducerSettings =
    withProperty(ProducerConfig.LINGER_MS_CONFIG, lingerDuration.toMillis.toString)

  /**
   * @param compression
   *   The compression codec to use when publishing records. Compression is of full batches of data, so the efficacy of
   *   batching will also impact the compression ratio (more batching means better compression). See also
   *   [[withLinger]].
   */
  def withCompression(compression: ProducerCompression): ProducerSettings =
    withProperties(compression.properties)

  /**
   * Sets the Kafka property `enable.idempotence`.
   *
   * @param idempotence
   *   when `true` the producer writes idempotently: each record is assigned a sequence number so the broker can
   *   deduplicate retries. When this method is not called, the default of the Kafka producer client applies, which is
   *   `true`. Set to `false` to disable sequence tracking (e.g. for tests, or high-throughput producing where
   *   occasional duplicates on retry are acceptable). Creating a transactional producer with idempotence disabled fails
   *   with a Kafka `ConfigException`.
   */
  def withIdempotence(idempotence: Boolean): ProducerSettings =
    withProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, idempotence.toString)

  /**
   * @param sendBufferSize
   *   The maximum number of record chunks that can queue up while waiting for the underlying producer to become
   *   available. Performance critical users that publish a lot of records one by one (instead of in chunks), should
   *   consider increasing this value, for example to `10240`.
   */
  def withSendBufferSize(sendBufferSize: Int): ProducerSettings =
    copy(sendBufferSize = sendBufferSize)

  /**
   * Configure retries for authorization or authentication errors.
   *
   * If you want to retry other (retriable) exceptions, please use the
   * [[https://kafka.apache.org/documentation/#producerconfigs_retries retries configuration property]].
   *
   * ⚠️ Retrying may cause records to be produced in a different order than the order in which they were given to
   * zio-kafka.
   *
   * @param authErrorRetrySchedule
   *   The schedule at which the producer will retry producing, even when producing fails with an
   *   [[org.apache.kafka.common.errors.AuthorizationException]] or
   *   [[org.apache.kafka.common.errors.AuthenticationException]].
   *
   * This setting helps with failed producing due to too slow authorization or authentication in the broker.
   *
   * For example, to retry 5 times, spaced by 500ms, you can set this to
   * {{{Schedule.recurs(5) && Schedule.spaced(500.millis)}}}
   *
   * The default is `Schedule.stop`: a produce call fails on the first auth error.
   */
  def withAuthErrorRetrySchedule(authErrorRetrySchedule: Schedule[Any, Throwable, Any]): ProducerSettings =
    copy(authErrorRetrySchedule = authErrorRetrySchedule)

  /**
   * @param diagnostics
   *   an optional callback for key events in the producer life-cycle. The callbacks will be executed in a separate
   *   fiber. Since the events are queued, failure to handle these events leads to out of memory errors.
   */
  def withDiagnostics(diagnostics: Producer.ProducerDiagnostics): ProducerSettings =
    copy(diagnostics = diagnostics)

  /**
   * @param metricLabels
   *   The labels given to all metrics collected by the zio-kafka producer. By default, no labels are set.
   *
   * For applications with multiple producers it is recommended to set some metric labels. For example, one can imagine
   * a producer-id that can be used as a label:
   *
   * {{{
   * import zio.metrics.MetricLabel
   *
   * val producerId = "orders-producer"
   *
   * val settings: ProducerSettings =
   *   ProducerSettings(List("localhost:9092")).withMetricsLabels(Set(MetricLabel("producer-id", producerId)))
   * }}}
   *
   * This setting is ignored when an alternative [[ProducerSettings.withMetricsObserver metrics observer]] is set.
   */
  def withMetricsLabels(metricLabels: Set[MetricLabel]): ProducerSettings =
    copy(metricLabels = metricLabels)

  /**
   * @param observer
   *   a custom [[zio.kafka.producer.metrics.ProducerMetricsObserver]] implementation for collecting producer metrics.
   *   When not set, the default zio-metrics based implementation is used.
   *
   * Use this to integrate with alternative metrics backends (Dropwizard, Micrometer, etc.) or to customize histogram
   * boundaries.
   *
   * Use [[zio.kafka.producer.metrics.ProducerMetricsObserver.NoOp]] to disable metric collection.
   */
  def withMetricsObserver(observer: ProducerMetricsObserver): ProducerSettings =
    copy(metricsObserver = Some(observer))

  /** When p evaluates to true, apply f on the settings. */
  def when(p: => Boolean)(f: ProducerSettings => ProducerSettings): ProducerSettings =
    if (p) f(this) else this

}

/**
 * Creates [[ProducerSettings]].
 */
object ProducerSettings {

  /** Creates producer settings with the given bootstrap servers and the defaults for all other settings. */
  def apply(
    bootstrapServers: List[String]
  ): ProducerSettings =
    ProducerSettings().withBootstrapServers(bootstrapServers)
}
