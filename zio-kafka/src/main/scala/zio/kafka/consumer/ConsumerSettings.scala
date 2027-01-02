package zio.kafka.consumer

import org.apache.kafka.clients.consumer.{
  ConsumerConfig,
  CooperativeStickyAssignor,
  GroupProtocol => JGroupProtocol,
  RangeAssignor
}
import org.apache.kafka.common.IsolationLevel
import zio._
import zio.kafka.consumer.Consumer.OffsetRetrieval
import zio.kafka.consumer.fetch.{ FetchStrategy, QueueSizeBasedFetchStrategy }
import zio.kafka.consumer.metrics.ConsumerMetricsObserver
import zio.kafka.security.KafkaCredentialStore
import zio.metrics.MetricLabel

import java.util.Locale
import scala.jdk.CollectionConverters._

/**
 * Settings for the consumer.
 *
 * To stay source compatible with future releases, you are recommended to construct the settings as follows:
 * {{{
 * ConsumerSettings(List("localhost:9092"))
 *   .tuneForHighThroughput
 *   .withGroupId("my-group")
 *   .withProperties("security.protocol" -> "SSL")
 * }}}
 *
 * @see
 *   [[https://zio.dev/zio-kafka/consumer/ Consumer]]
 */
final case class ConsumerSettings(
  properties: Map[String, AnyRef] = Map.empty,
  closeTimeout: Duration = 30.seconds,
  pollTimeout: Duration = 50.millis,
  commitTimeout: Duration = ConsumerSettings.defaultCommitTimeout,
  offsetRetrieval: OffsetRetrieval = OffsetRetrieval.Auto(),
  rebalanceListener: RebalanceListener = RebalanceListener.noop,
  rebalanceSafeCommits: Boolean = false,
  maxRebalanceDuration: Option[Duration] = None,
  fetchStrategy: FetchStrategy = QueueSizeBasedFetchStrategy(),
  metricLabels: Set[MetricLabel] = Set.empty,
  metricsObserver: Option[ConsumerMetricsObserver] = None,
  runloopMetricsSchedule: Schedule[Any, Unit, Long] = Schedule.fixed(500.millis),
  authErrorRetrySchedule: Schedule[Any, Throwable, Any] = Schedule.recurs(5) && Schedule.spaced(500.millis),
  maxStreamPullIntervalOption: Option[Duration] = None,
  diagnostics: Consumer.ConsumerDiagnostics = Consumer.NoDiagnostics,
  emptyPollCountToMetaRefresh: Option[Int] = None
) {
  import ConsumerSettings._

  /**
   * Tunes the consumer for high throughput.
   *
   * Sets poll timeout to 500 ms, `max.poll.records` to 2000 and `partitionPreFetchBufferLimit` to 4096.
   *
   * @see
   *   [[ConsumerSettings.withPollTimeout]]
   * @see
   *   [[ConsumerSettings.withMaxPollRecords]]
   * @see
   *   [[zio.kafka.consumer.fetch.QueueSizeBasedFetchStrategy]]
   */
  def tuneForHighThroughput: ConsumerSettings =
    this
      .withPollTimeout(500.millis)
      .withMaxPollRecords(2000)
      .withFetchStrategy(QueueSizeBasedFetchStrategy(partitionPreFetchBufferLimit = 4096))

  /**
   * Tunes the consumer for low latency.
   *
   * Sets poll timeout to 50 ms, `max.poll.records` to 100 and `partitionPreFetchBufferLimit` to 512.
   *
   * @see
   *   [[ConsumerSettings.withPollTimeout]]
   * @see
   *   [[ConsumerSettings.withMaxPollRecords]]
   * @see
   *   [[zio.kafka.consumer.fetch.QueueSizeBasedFetchStrategy]]
   */
  def tuneForLowLatency: ConsumerSettings =
    this
      .withPollTimeout(50.millis)
      .withMaxPollRecords(100)
      .withFetchStrategy(QueueSizeBasedFetchStrategy(partitionPreFetchBufferLimit = 512))

  /** Sets `bootstrap.servers` to the given servers, joined with commas. It replaces the servers set before. */
  def withBootstrapServers(servers: List[String]): ConsumerSettings =
    withProperty(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, servers.mkString(","))

  /**
   * The maximum time that closing the Kafka consumer may take when the scope of the consumer closes. The default is 30
   * seconds.
   */
  def withCloseTimeout(timeout: Duration): ConsumerSettings =
    copy(closeTimeout = timeout)

  /**
   * The maximum time that zio-kafka waits for a commit to complete.
   *
   * Note: this configuration also affects the duration in which records should be processed when `rebalanceSafeCommits`
   * is enabled.
   */
  def withCommitTimeout(timeout: Duration): ConsumerSettings =
    copy(commitTimeout = timeout)

  /** Sets Kafka's `client.id`, a name that identifies this client in broker logs and in the Kafka client's metrics. */
  def withClientId(clientId: String): ConsumerSettings =
    withProperty(ConsumerConfig.CLIENT_ID_CONFIG, clientId)

  /** Sets Kafka's `group.id`, the consumer group that this consumer belongs to. */
  def withGroupId(groupId: String): ConsumerSettings =
    withProperty(ConsumerConfig.GROUP_ID_CONFIG, groupId)

  private[consumer] def hasGroupId: Boolean =
    properties.contains(ConsumerConfig.GROUP_ID_CONFIG)

  /** Sets Kafka's `group.instance.id`, the unique id of this consumer in its group (static membership). */
  def withGroupInstanceId(groupInstanceId: String): ConsumerSettings =
    withProperty(ConsumerConfig.GROUP_INSTANCE_ID_CONFIG, groupInstanceId)

  /**
   * Which offset to start consuming from for new partitions.
   *
   * The options are:
   * {{{
   *   // no-check: sketch, getOffsets and defaultStrategy are placeholders
   *   import zio.kafka.consumer.Consumer._
   *   OffsetRetrieval.Auto(AutoOffsetStrategy.Latest) // the default
   *   OffsetRetrieval.Auto(AutoOffsetStrategy.Earliest)
   *   OffsetRetrieval.Auto(AutoOffsetStrategy.None)
   *   OffsetRetrieval.External(getOffsets, defaultStrategy)
   *   OffsetRetrieval.Manual(getOffsets, defaultStrategy) // deprecated
   * }}}
   *
   * The `Auto` options make consuming start from the latest committed offset. When no committed offset is available,
   * the given offset strategy is used and consuming starts from the `Latest` offset (the default), the `Earliest`
   * offset, or results in an error for `None`.
   *
   * The option `External` (and deprecated `Manual`) allows fine-grained control over which offset to start consumption
   * from. The provided `getOffsets` function should return an offset for each topic-partition that is being assigned.
   * When the returned offset is smaller than the log start offset or larger than the log end offset, the
   * `defaultStrategy` is used and consuming starts from the `Latest` offset (the default), the `Earliest` offset, or
   * results in an error for `None`.
   *
   * When the returned map does ''not'' contain an entry for a topic-partition, the consumer will continue from the last
   * committed offset. When no committed offset is available, the `defaultStrategy` is used and consuming starts from
   * the `Latest` offset (the default), the `Earliest` offset, or results in an error for `None`.
   *
   * `External` allows you to optionally provide the `leaderEpoch` together with the offset. It is recommended you
   * provide the leaderEpoch if you can as it prevents consuming from a broker that is unaware it is no longer a leader.
   * The older `Manual` works the same as `External`, except that it does not allow you to provide a leaderEpoch.
   * `Manual` is deprecated and will be removed in a future zio-kafka release.
   *
   * This configuration applies to both subscribed and assigned partitions.
   *
   * This method sets the `auto.offset.reset` Kafka configuration. See
   * https://kafka.apache.org/documentation/#consumerconfigs_auto.offset.reset for more information.
   */
  def withOffsetRetrieval(retrieval: OffsetRetrieval): ConsumerSettings = {
    val (updatedRetrieval, resetStrategy) = retrieval match {
      case r @ OffsetRetrieval.Auto(reset)                  => (r, reset)
      case r @ OffsetRetrieval.External(_, defaultStrategy) => (r, defaultStrategy)
      case r @ OffsetRetrieval.Manual(_, defaultStrategy)   => (r.toExternal, defaultStrategy)
    }
    copy(offsetRetrieval = updatedRetrieval)
      .withProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, resetStrategy.toConfig)
  }

  /**
   * The maximum time to block while polling the Kafka consumer. The Kafka consumer will return earlier when the maximum
   * number of record to poll (see https://kafka.apache.org/documentation/#consumerconfigs_max.poll.records) is
   * collected.
   *
   * The default is `50ms` which is good for low latency applications. Set this higher, e.g. `500ms` for better
   * throughput.
   */
  def withPollTimeout(timeout: Duration): ConsumerSettings =
    copy(pollTimeout = timeout)

  /**
   * Set Kafka's `max.poll.interval.ms` configuration. See
   * https://kafka.apache.org/44/configuration/consumer-configs/#consumerconfigs_max.poll.interval.ms for more
   * information.
   *
   * The default is 5 minutes. Make sure that all records from a single poll can be processed in this interval. See also
   * the [[withMaxPollRecords maxPollRecords]] and [[withMaxStreamPullInterval maxStreamPullInterval]] configurations.
   */
  def withMaxPollInterval(maxPollInterval: Duration): ConsumerSettings =
    withProperty(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, maxPollInterval.toMillis.toString)

  /**
   * The maximum time a stream may run without pulling a chunk of records.
   *
   * Zio-kafka uses this value to determine whether a stream stopped processing. This is to safeguard against alive
   * consumers in the consumer group which hold partition assignments but make no progress. If no chunks are pulled by
   * user code from a partition stream for this interval (while data is available) we consider the stream to be halted.
   * When this happens we interrupt the stream with a failure. In addition, the entire consumer is shutdown. In future
   * versions of zio-kafka we may (instead of a shutdown) stop only the affected subscription.
   *
   * Make sure that all records from a single poll (see [[withMaxPollRecords maxPollRecords]]) can be processed in this
   * interval, even when there is no concurrency because the records are all in the same partition.
   *
   * The default is equal to [[withMaxPollInterval maxPollInterval]].
   */
  def withMaxStreamPullInterval(maxStreamPullInterval: Duration): ConsumerSettings =
    copy(maxStreamPullIntervalOption = Some(maxStreamPullInterval))

  /**
   * Set Kafka's `max.poll.records` configuration. See
   * https://kafka.apache.org/documentation/#consumerconfigs_max.poll.records for more information.
   *
   * The default is 500.
   */
  def withMaxPollRecords(maxPollRecords: Int): ConsumerSettings =
    withProperty(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords.toString)

  /** Sets a Kafka consumer property. It replaces a value that was set before for the same key. */
  def withProperty(key: String, value: AnyRef): ConsumerSettings =
    copy(properties = properties + (key -> value))

  /** Sets the given Kafka consumer properties. They replace values that were set before for the same keys. */
  def withProperties(kvs: (String, AnyRef)*): ConsumerSettings =
    withProperties(kvs.toMap)

  /** Sets the given Kafka consumer properties. They replace values that were set before for the same keys. */
  def withProperties(kvs: Map[String, AnyRef]): ConsumerSettings =
    copy(properties = properties ++ kvs)

  /**
   * Sets a listener that is called when partitions are assigned to, revoked from, or lost by this consumer. It replaces
   * the listener set before.
   *
   * The Kafka consumer calls the listener while it polls, and waits until its effects are done.
   */
  def withRebalanceListener(listener: RebalanceListener): ConsumerSettings =
    copy(rebalanceListener = listener)

  /**
   * @param value
   *   Whether to hold up a rebalance until all offsets of consumed messages have been committed. The default is
   *   `false`, but the recommended value is `true` as it prevents duplicate messages.
   *
   * Use `false` when:
   *   - your streams do not commit, or
   *   - your streams require access to the consumer (the consumer is not available until the rebalance is done), or
   *   - when it is okay to process records twice (possibly concurrently), for example, because processing is
   *     idempotent.
   *
   * When `true`, messages consumed from revoked partitions must be committed before we allow the rebalance to continue.
   *
   * When a partition is revoked, consuming the messages will be taken over by another consumer. The other consumer will
   * continue from the committed offset. It is therefore important that this consumer commits offsets of all consumed
   * messages. Therefore, by holding up the rebalance until these commits are done, we ensure that the new consumer will
   * start from the correct offset.
   *
   * During a rebalance no new messages can be received _for any stream_. Therefore, _all_ streams are deprived of new
   * messages until the revoked streams are ready committing.
   *
   * Rebalances are held up for at most 3/5 of `maxPollInterval` (see [[withMaxPollInterval]]), by default this
   * calculates to 3 minutes but this value can be changed with [[#withMaxRebalanceDuration]]. In this time your program
   * should be able to process up to [[withMaxPollRecords maxPollRecords]] records, including commits! Commits take time
   * as well. Zio-kafka assumes [[#withCommitTimeout]] as worse case (defaults to 15 seconds). Therefore, with all
   * default settings, your program has 2 minutes and 45 seconds to process and commit the records.
   *
   * External commits (that is, commits to an external system, e.g. a relational database) must be registered to the
   * consumer with [[Consumer.registerExternalCommits]].
   *
   * When this consumer is coupled to a TransactionalProducer, `rebalanceSafeCommits` must be enabled. In addition, it
   * is required to use a partition assignor that revokes all partitions during a rebalance. In particular, this
   * excludes the `CooperativeStickyAssignor`.
   *
   * When `false`, streams for revoked partitions may continue to run even though the rebalance is not held up. Any
   * offset commits from these streams have a high chance of being delayed (commits are not possible during some phases
   * of a rebalance). The consumer that takes over the partition will likely not see these delayed commits and will
   * start from an earlier offset. The result is that some messages are processed twice and concurrently.
   */
  def withRebalanceSafeCommits(value: Boolean): ConsumerSettings =
    copy(rebalanceSafeCommits = value)

  /**
   * @param value
   *   Maximum time spent in the rebalance callback when `rebalanceSafeCommits` is enabled.
   *
   * In this time zio-kafka awaits processing of records and the completion of commits.
   *
   * By default, this value is set to 3/5 of `maxPollInterval` which by default calculates to 3 minutes. Only values
   * between `commitTimeout` and `maxPollInterval` are useful. Lower values make zio-kafka stop waiting for commits
   * right away, higher values lead to lost partitions.
   *
   * See [[#withRebalanceSafeCommits]] for more information.
   */
  def withMaxRebalanceDuration(value: Duration): ConsumerSettings =
    copy(maxRebalanceDuration = Some(value))

  /** Sets the group protocol. */
  def withGroupProtocol(groupProtocol: GroupProtocol): ConsumerSettings =
    withProperty(ConsumerConfig.GROUP_PROTOCOL_CONFIG, groupProtocol.name)

  /** Force use of the classic group protocol. */
  def withClassicGroupProtocol(): ConsumerSettings =
    withGroupProtocol(ClassicGroupProtocol)

  /** Enable the KIP-848 consumer group protocol. */
  def withConsumerGroupProtocol(): ConsumerSettings =
    withGroupProtocol(ConsumerGroupProtocol)

  /** Sets the properties of the given credential store, for example the TLS key store and trust store. */
  def withCredentials(credentialsStore: KafkaCredentialStore): ConsumerSettings =
    withProperties(credentialsStore.properties)

  /**
   * @param partitionPreFetchBufferLimit
   *   The queue size at or below which more records are fetched and buffered (per partition). This buffer improves
   *   throughput and supports varying downstream message processing time, while maintaining some backpressure. Large
   *   values effectively disable backpressure at the cost of high memory usage, low values will effectively disable
   *   prefetching in favor of low memory consumption. The number of records that is fetched on every poll is controlled
   *   by the `max.poll.records` setting, the number of records fetched for every partition is somewhere between 0 and
   *   `max.poll.records`.
   *
   * The default value for this parameter is 1024. It is calculated by taking 2 * the default `max.poll.records` of 500,
   * rounded to the nearest power of 2.
   *
   * The value `0` disables pre-fetching.
   */
  def withPartitionPreFetchBufferLimit(partitionPreFetchBufferLimit: Int): ConsumerSettings =
    copy(fetchStrategy = QueueSizeBasedFetchStrategy(partitionPreFetchBufferLimit))

  /**
   * Disables partition record pre-fetching.
   */
  def withoutPartitionPreFetching: ConsumerSettings =
    withPartitionPreFetchBufferLimit(0)

  /**
   * @param fetchStrategy
   *   The fetch strategy which selects which partitions can fetch data in the next poll. The default is to use the
   *   [[zio.kafka.consumer.fetch.QueueSizeBasedFetchStrategy]] with a `partitionPreFetchBufferLimit` parameter of 1024,
   *   which is calculated by taking 2 * the default `max.poll.records` of 500, rounded to the nearest power of 2.
   */
  def withFetchStrategy(fetchStrategy: FetchStrategy): ConsumerSettings =
    copy(fetchStrategy = fetchStrategy)

  /**
   * @param metricLabels
   *   The labels given to all metrics collected by the zio-kafka consumer. By default, no labels are set.
   *
   * For applications with multiple consumers it is recommended to set some metric labels. For example, if one is used,
   * the consumer group id could be used as a label:
   *
   * {{{
   * import zio.metrics.MetricLabel
   *
   * def labelled(consumerSettings: ConsumerSettings, groupId: String): ConsumerSettings =
   *   consumerSettings.withMetricsLabels(Set(MetricLabel("group-id", groupId)))
   * }}}
   *
   * This setting is ignored when an alternative [[ConsumerSettings.withMetricsObserver metrics observer]] is set.
   */
  def withMetricsLabels(metricLabels: Set[MetricLabel]): ConsumerSettings =
    copy(metricLabels = metricLabels)

  /**
   * @param observer
   *   a custom [[zio.kafka.consumer.metrics.ConsumerMetricsObserver]] implementation for collecting consumer metrics.
   *   When not set, the default zio-metrics based implementation is used.
   *
   * Use this to integrate with alternative metrics backends (Dropwizard, Micrometer, etc.) or to customize histogram
   * boundaries.
   *
   * Use the [[zio.kafka.consumer.metrics.ConsumerMetricsObserver.NoOp]] to disable metric collection.
   */
  def withMetricsObserver(observer: ConsumerMetricsObserver): ConsumerSettings =
    copy(metricsObserver = Some(observer))

  /**
   * @param runloopMetricsSchedule
   *   The schedule at which the runloop metrics are measured. Example runloop metrics are queue sizes and number of
   *   outstanding commits. The default is to measure every 500ms.
   *
   * The runloop starts a fiber that collects the metrics on the given schedule. This fiber is not started when
   * `metricsObserver` exactly equals [[zio.kafka.consumer.metrics.ConsumerMetricsObserver.NoOp]]. Another option is to
   * set the schedule to `Schedule.stop`, which measures once and then stops.
   */
  def withRunloopMetricsSchedule(runloopMetricsSchedule: Schedule[Any, Unit, Long]): ConsumerSettings =
    copy(runloopMetricsSchedule = runloopMetricsSchedule)

  /**
   * @param authErrorRetrySchedule
   *   The schedule at which the consumer will retry polling the broker for more records, even though a poll fails with
   *   an [[org.apache.kafka.common.errors.AuthorizationException]] or
   *   [[org.apache.kafka.common.errors.AuthenticationException]].
   *
   * This setting helps with failed polls due to too slow authorization or authentication in the broker. You may also
   * consider increasing `pollTimeout` to reduce auth-work on the broker.
   *
   * Set to `Schedule.stop` to fail the consumer on the first auth error.
   *
   * The default is `Schedule.recurs(5) && Schedule.spaced(500.millis)` which is, to retry 5 times, spaced by 500ms.
   */
  def withAuthErrorRetrySchedule(authErrorRetrySchedule: Schedule[Any, Throwable, Any]): ConsumerSettings =
    copy(authErrorRetrySchedule = authErrorRetrySchedule)

  /**
   * When set, enables a metadata-refresh probe after this many consecutive empty polls for a topic.
   *
   * After `n` consecutive polls that returned no records for a topic, even though its partitions were resumed for the
   * poll, `committed()` is called for one of the assigned partitions of that topic to force a broker round-trip. This
   * surfaces any [[org.apache.kafka.common.errors.TopicAuthorizationException]] that `poll()` would otherwise swallow
   * silently when a READ ACL is denied at runtime.
   *
   * The probe is disabled by default. A value of `3` is a reasonable starting point.
   *
   * Note: users subscribing to a very large number of topics may want to set a higher value or leave this disabled,
   * since each probe issues a request to the broker.
   */
  def withEmptyPollCountToMetaRefresh(count: Int): ConsumerSettings =
    copy(emptyPollCountToMetaRefresh = Some(count))

  /**
   * Controls how to consume records produced transactionally.
   *
   * @param readCommitted
   *   when `true`, only consume records which have been committed, when `false`, consume all records, even records
   *   which are part of an aborted transaction. Non-transactional records will be consumed unconditionally in either
   *   mode.
   *
   * Note that Kafka's default is to read all records (`readCommitted = false`).
   */
  def withReadCommitted(readCommitted: Boolean = true): ConsumerSettings = {
    val isolationLevel = if (readCommitted) IsolationLevel.READ_COMMITTED else IsolationLevel.READ_UNCOMMITTED
    withProperty(ConsumerConfig.ISOLATION_LEVEL_CONFIG, isolationLevel.toString)
  }

  /**
   * @param diagnostics
   *   an optional callback for key events in the consumer life-cycle. The callbacks will be executed in a separate
   *   fiber. Since the events are queued, failure to handle these events leads to out of memory errors.
   */
  def withDiagnostics(diagnostics: Consumer.ConsumerDiagnostics): ConsumerSettings =
    copy(diagnostics = diagnostics)

  /** When p evaluates to true, apply f on the settings. */
  def when(p: => Boolean)(f: ConsumerSettings => ConsumerSettings): ConsumerSettings =
    if (p) f(this) else this

  /**
   * Configuration for the underlying java Kafka client.
   */
  def driverSettings: Map[String, AnyRef] =
    Map(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG -> "false") ++
      Option.when(rebalanceSafeCommits && !consumerGroupProtocolEnabled)(
        ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG -> classOf[RangeAssignor].getName
      ) ++
      properties

  private[kafka] def validate: ZIO[Any, IllegalArgumentException, Unit] =
    failOnErrors {
      assert(
        booleanProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG).getOrElse(true),
        s"Because zio-kafka does pre-fetching, auto commit is not supported, do not set config ${ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG}."
      ) ++
        assert(
          commitTimeout.toNanos > 2L * pollTimeout.toNanos,
          s"Commit timeout must be larger than 2 * pollTimeout, saw commitTimeout ${commitTimeout} and pollTimeout ${pollTimeout}."
        ) ++
        assert(
          !offsetRetrieval.isInstanceOf[OffsetRetrieval.Manual],
          "OffsetRetrieval.Manual is no longer supported. Switch to OffsetRetrieval.External, use " +
            "OffsetRetrieval.Manual.toExternal to convert an existing Manual implementation, " +
            "or use ConsumerSettings.withOffsetRetrieval which converts it automatically."
        ) ++
        assert(
          consumerGroupProtocolEnabled ==> (
            !properties.contains("session.timeout.ms") &&
              !properties.contains("heartbeat.interval.ms") &&
              !properties.contains("partition.assignment.strategy")
          ),
          "When the consumer group protocol is enabled, " +
            "properties `partition.assignment.strategy`, `session.timeout.ms` and `heartbeat.interval.ms` " +
            "must not be set."
        )
    }

  // NOTE: It is assumed that `validate` is invoked as well.
  private[kafka] def validateForTransactional: ZIO[Any, IllegalArgumentException, Unit] =
    failOnErrors {
      assert(
        rebalanceSafeCommits,
        "RebalanceSafeCommits must be enabled when the consumer is used with a transactional producer."
      ) ++
        assert(
          !listStringProperty(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG)
            .contains(classOf[CooperativeStickyAssignor].getName),
          "A partition assigner that revokes all partitions during a rebalance is required when the consumer is used " +
            s"with a transactional producer, therefore ${classOf[CooperativeStickyAssignor].getSimpleName} is not " +
            "supported."
        )
    }

  // noinspection SimplifyUnlessInspection
  private def failOnErrors(errors: Chunk[String]): ZIO[Any, IllegalArgumentException, Unit] =
    if (errors.isEmpty) ZIO.unit
    else {
      val errorCount = if (errors.size <= 1) "" else s" (${errors.size} errors)"
      ZIO.fail(new IllegalArgumentException(errors.mkString(s"Invalid consumer settings$errorCount: ", " ", "")))
    }

  // Parse list in a way that is roughly compatible with how Kafka does this in
  // org.apache.kafka.common.config.ConfigDef.parseType:
  private def listStringProperty(configName: String): Chunk[String] = {
    val values = properties.getOrElse(configName, "") match {
      case c: Class[_] => Chunk.single(c.getName)
      case l: java.util.List[_] =>
        Chunk.from(l.asScala).map {
          case c: Class[_] => c.getName
          case o           => o.toString
        }
      case o => Chunk.from(o.toString.split(','))
    }
    values.map(_.trim).filter(_.nonEmpty)
  }

  // Parse booleans in a way compatible with how Kafka does this in org.apache.kafka.common.config.ConfigDef.parseType:
  private def booleanProperty(configName: String): Option[Boolean] =
    properties.get(configName).map(_.toString.trim.equalsIgnoreCase("false"))

  private def assert(assertion: => Boolean, error: String): Chunk[String] =
    if (assertion) Chunk.empty else Chunk.single(error)

  private def consumerGroupProtocolEnabled: Boolean = {
    val groupProtocol = properties
      .get(ConsumerConfig.GROUP_PROTOCOL_CONFIG)
      .map(_.toString)
      .getOrElse(ConsumerConfig.DEFAULT_GROUP_PROTOCOL)
      .toLowerCase(Locale.ROOT)
    groupProtocol == JGroupProtocol.CONSUMER.name.toLowerCase(Locale.ROOT)
  }
}

/** Constructors for [[ConsumerSettings]]. */
object ConsumerSettings {

  /** The default commit timeout: 15 seconds. See [[ConsumerSettings.withCommitTimeout]]. */
  val defaultCommitTimeout: Duration = 15.seconds

  /** Creates settings with the given bootstrap servers. All other settings have their default value. */
  def apply(bootstrapServers: List[String]): ConsumerSettings =
    new ConsumerSettings().withBootstrapServers(bootstrapServers)

  private final implicit class BooleanImplies(private val p: Boolean) extends AnyVal {

    /** Boolean implies operator. */
    def ==>(q: => Boolean): Boolean = !p || q
  }
}
