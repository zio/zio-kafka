package zio.kafka.consumer

import org.apache.kafka.clients.consumer.{
  ConsumerConfig,
  ConsumerPartitionAssignor,
  CooperativeStickyAssignor,
  RangeAssignor,
  RoundRobinAssignor,
  StickyAssignor
}
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import zio._
import zio.kafka.ZIOSpecDefaultSlf4j
import zio.kafka.consumer.Consumer.{ AutoOffsetStrategy, ConsumerDiagnostics, OffsetEpoch, OffsetRetrieval }
import zio.kafka.consumer.diagnostics.DiagnosticEvent
import zio.kafka.consumer.diagnostics.DiagnosticEvent.{ ConsumerFinalized, RunloopFinalized, SubscriptionFinalized }
import zio.kafka.diagnostics.{ Diagnostics, SlidingDiagnostics }
import zio.kafka.producer.TransactionalProducer
import zio.kafka.serde.{ Deserializer, Serde }
import zio.kafka.testkit.KafkaTestUtils.consumerSettings
import zio.kafka.testkit.{ Kafka, KafkaRandom, KafkaTestUtils }
import zio.stream.{ ZSink, ZStream }
import zio.test.Assertion._
import zio.test.TestAspect._
import zio.test._

import java.time.Instant
import java.time.temporal.ChronoUnit
import scala.jdk.OptionConverters.RichOptional
import scala.reflect.ClassTag

//noinspection SimplifyAssertInspection
object ConsumerSpec extends ZIOSpecDefaultSlf4j with KafkaRandom {
  override val kafkaPrefix: String = "consumespec"

  // Note: all consumers in this suite must use the given `groupProtocol`.
  private def commonSuite(groupProtocol: GroupProtocol) =
    suite(s"$groupProtocol suite")(
      test("plainStream emits messages for a topic subscription") {
        val kvs = (1 to 5).toList.map(i => (s"key$i", s"msg$i"))
        for {
          topic  <- randomTopic
          client <- randomClient
          group  <- randomGroup

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          records <- consumer
                       .plainStream(Subscription.Topics(Set(topic)), Serde.string, Serde.string)
                       .take(5)
                       .runCollect
          kvOut = records.map(r => (r.record.key, r.record.value)).toList
        } yield assertTrue(kvOut == kvs)
      },
      test("plainStream in rebalanceSafeCommits mode with commits") {
        val kvs = (1 to 5).toList.map(i => (s"key$i", s"msg$i"))
        for {
          topic  <- randomTopic
          client <- randomClient
          group  <- randomGroup

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

          settings <-
            KafkaTestUtils.consumerSettings(client, Some(group), `max.poll.records` = 1, groupProtocol = groupProtocol)
          consumer <- Consumer.make(settings)
          records <- consumer
                       .plainStream(Subscription.Topics(Set(topic)), Serde.string, Serde.string)
                       .tap(_.offset.commit)
                       .take(5)
                       .runCollect
          kvOut = records.map(r => (r.record.key, r.record.value)).toList
        } yield assertTrue(kvOut == kvs)
      },
      test("chunk sizes") {
        val kvs = (1 to 100).toList.map(i => (s"key$i", s"msg$i"))
        for {
          topic  <- randomTopic
          client <- randomClient
          group  <- randomGroup

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          sizes <- consumer
                     .plainStream(Subscription.Topics(Set(topic)), Serde.string, Serde.string)
                     .take(100)
                     .mapChunks(c => Chunk(c.size))
                     .runCollect
        } yield assert(sizes)(forall(isGreaterThan(1)))
      },
      test("Manual subscription without groupId works properly") {
        val kvs = (1 to 5).toList.map(i => (s"key$i", s"msg$i"))
        for {
          topic  <- randomTopic
          client <- randomClient

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

          consumer <- KafkaTestUtils.makeConsumer(client, groupProtocol = groupProtocol)
          records <-
            consumer
              .plainStream(
                Subscription.Manual(Set(new org.apache.kafka.common.TopicPartition(topic, 0))),
                Serde.string,
                Serde.string
              )
              .take(5)
              .runCollect
          kvOut = records.map(r => (r.record.key, r.record.value)).toList
        } yield assert(kvOut)(equalTo(kvs))
      },
      test("plainStream receives messages for a pattern subscription") {
        val topic = "pattern" + (1000 + scala.util.Random.nextInt(9000))
        for {
          client   <- randomClient
          group    <- randomGroup
          _        <- KafkaTestUtils.createCustomTopic(topic)
          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.scheduledProduce(producer, topic, Schedule.recurs(100)).runDrain.forkScoped
          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          _ <- consumer
                 .plainStream(Subscription.Pattern("pattern[0-9]+".r), Serde.string, Serde.string)
                 .take(5)
                 .runCollect
          _ <- ZIO.logError("end of test")
        } yield assertCompletes
      },
      test("receive only messages from the subscribed topic-partition when creating a manual subscription") {
        val partitionCount = 5

        for {
          client <- randomClient
          group  <- randomGroup
          topic  <- randomTopic

          _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          producer <- KafkaTestUtils.makeProducer
          _ <- ZIO.foreachDiscard(1 to partitionCount) { i =>
                 KafkaTestUtils.produceMany(
                   producer,
                   topic,
                   partition = i % partitionCount,
                   kvs = List(s"key$i" -> s"msg$i")
                 )
               }

          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          record <- consumer
                      .plainStream(Subscription.manual(topic, partition = 2), Serde.string, Serde.string)
                      .take(1)
                      .runHead
          kvOut = record.map(r => (r.record.key, r.record.value))
        } yield assert(kvOut)(isSome(equalTo("key2" -> "msg2")))
      },
      test("receive from the right offset when creating a manual subscription with manual seeking") {
        val partitionCount = 5

        val manualOffsetSeek = 3

        for {
          client <- randomClient
          group  <- randomGroup
          topic  <- randomTopic

          _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          producer <- KafkaTestUtils.makeProducer
          _ <- ZIO.foreachDiscard(1 to partitionCount) { i =>
                 KafkaTestUtils.produceMany(
                   producer,
                   topic,
                   partition = i % partitionCount,
                   kvs = (0 to 9).map(j => s"key$i-$j" -> s"msg$i-$j")
                 )
               }

          offsetRetrieval =
            OffsetRetrieval.External(tps => ZIO.succeed(tps.map(_ -> OffsetEpoch(manualOffsetSeek.toLong, None)).toMap))
          consumer <- KafkaTestUtils.makeConsumer(
                        client,
                        Some(group),
                        offsetRetrieval = offsetRetrieval,
                        groupProtocol = groupProtocol
                      )
          record <- consumer
                      .plainStream(Subscription.manual(topic, partition = 2), Serde.string, Serde.string)
                      .take(1)
                      .runHead
          kvOut = record.map(r => (r.record.key, r.record.value))
        } yield assert(kvOut)(isSome(equalTo("key2-3" -> "msg2-3")))
      },
      test("restart from the committed position") {
        val data = (1 to 10).toList.map(i => s"key$i" -> s"msg$i")
        for {
          topic  <- randomTopic
          group  <- randomGroup
          first  <- randomClient
          second <- randomClient

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, 0, data)

          consumer1 <- KafkaTestUtils.makeConsumer(first, Some(group), groupProtocol = groupProtocol)
          firstResults <- for {
                            results <- consumer1
                                         .partitionedStream(Subscription.Topics(Set(topic)), Serde.string, Serde.string)
                                         .filter(_._1 == new TopicPartition(topic, 0))
                                         .flatMap(_._2)
                                         .take(5)
                                         .transduce(ZSink.collectAllN[CommittableRecord[String, String]](5))
                                         .mapConcatZIO { committableRecords =>
                                           val records     = committableRecords.map(_.record)
                                           val offsetBatch = OffsetBatch(committableRecords.map(_.offset))

                                           offsetBatch.commit.as(records)
                                         }
                                         .runCollect
                          } yield results

          consumer2 <- KafkaTestUtils.makeConsumer(second, Some(group), groupProtocol = groupProtocol)
          secondResults <- for {
                             results <-
                               consumer2
                                 .partitionedStream(Subscription.Topics(Set(topic)), Serde.string, Serde.string)
                                 .flatMap(_._2)
                                 .take(5)
                                 .transduce(ZSink.collectAllN[CommittableRecord[String, String]](20))
                                 .mapConcatZIO { committableRecords =>
                                   val records     = committableRecords.map(_.record)
                                   val offsetBatch = OffsetBatch(committableRecords.map(_.offset))

                                   offsetBatch.commit.as(records)
                                 }
                                 .runCollect
                           } yield results
        } yield assert((firstResults ++ secondResults).map(rec => rec.key() -> rec.value()).toList)(equalTo(data))
      },
      test("partitionedStream emits messages for each partition in a separate stream") {
        val messageCount   = 50
        val partitionCount = 5

        for {
          // Produce messages on several partitions
          topic  <- randomTopic
          group  <- randomGroup
          client <- randomClient

          _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          producer <- KafkaTestUtils.makeProducer
          _ <- ZIO.foreachDiscard(1 to messageCount) { i =>
                 KafkaTestUtils.produceMany(
                   producer,
                   topic,
                   partition = i % partitionCount,
                   kvs = List(s"key$i" -> s"msg$i")
                 )
               }

          // Consume messages
          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          messagesReceived <-
            ZIO.foreach((0 until partitionCount).toList)(i => Ref.make[Int](0).map(i -> _)).map(_.toMap)
          subscription = Subscription.topics(topic)
          fib <- consumer
                   .partitionedStream(subscription, Serde.string, Serde.string)
                   .flatMapPar(partitionCount) { case (_, partition) =>
                     partition
                       .mapZIO(record => messagesReceived(record.partition).update(_ + 1).as(record))
                   }
                   .take(messageCount.toLong)
                   .runDrain
                   .fork
          _                    <- fib.join
          messagesPerPartition <- ZIO.foreach(messagesReceived.values)(_.get)

        } yield assert(messagesPerPartition)(forall(equalTo(messageCount / partitionCount)))
      },
      test("fail when the consuming effect produces a failure") {
        val messageCount = 10
        val messages     = (1 to messageCount).toList.map(i => (s"key$i", s"msg$i"))

        for {
          topic  <- randomTopic
          group  <- randomGroup
          client <- randomClient

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, messages)

          subscription = Subscription.topics(topic)
          consumerSettings <- consumerSettings(client, Some(group), groupProtocol = groupProtocol)
          consumeResult <- Consumer
                             .consumeWith[Any, Any, String, String](
                               consumerSettings,
                               subscription,
                               Deserializer.string,
                               Deserializer.string
                             ) { _ =>
                               ZIO.die(new IllegalArgumentException("consumeWith failure"))
                             }
                             .exit
        } yield consumeResult.foldExit[TestResult](
          _ => assertCompletes,
          _ => assert("result")(equalTo("Expected consumeWith to fail"))
        )
      } @@ timeout(10.seconds),
      suite("stopConsumption")(
        test("stopConsumption must end streams while still processing commits") {
          for {
            topic  <- randomTopic
            group  <- randomGroup
            client <- randomClient

            producer <- KafkaTestUtils.makeProducer
            _ <- KafkaTestUtils
                   .produceOne(producer, topic, "key", "value")
                   .forever
                   .forkScoped

            consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
            _ <- consumer
                   .partitionedStream(Subscription.topics(topic), Serde.string, Serde.string)
                   .flatMapPar(Int.MaxValue) { case (_, partitionStream) =>
                     partitionStream.zipWithIndex.tap { case (record, idx) =>
                       consumer.stopConsumption *>
                         (consumer.stopConsumption <* ZIO.logDebug("Stopped consumption")).when(idx == 3) *>
                         record.offset.commit <* ZIO.logDebug(s"Committed $idx")
                     }.tap { case (_, idx) => ZIO.logDebug(s"Consumed $idx") }
                   }
                   .runDrain
                   .zipLeft(ZIO.logDebug("Stream completed"))
          } yield assertCompletes
        },
        test("process outstanding commits after a graceful shutdown") {
          val kvs   = (1 to 100).toList.map(i => (s"key$i", s"msg$i"))
          val topic = "test-outstanding-commits"
          for {
            group  <- randomGroup
            client <- randomClient

            producer <- KafkaTestUtils.makeProducer
            _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

            messagesReceived <- Ref.make[Int](0)
            consumer         <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
            offset <- consumer
                        .plainStream(Subscription.topics(topic), Serde.string, Serde.string)
                        .mapConcatZIO { record =>
                          for {
                            nr <- messagesReceived.updateAndGet(_ + 1)
                            _  <- consumer.stopConsumption.when(nr == 10)
                          } yield if (nr < 10) Seq(record.offset) else Seq.empty
                        }
                        .transduce(Consumer.collectOffsets)
                        .mapZIO(_.commit)
                        .runDrain *>
                        consumer.committed(Set(new TopicPartition(topic, 0))).map(_.values.head)
          } yield assert(offset.map(_.offset))(isSome(equalTo(9L)))
        },
        test("process outstanding commits after a graceful shutdown with aggregateAsync using `maxRebalanceDuration`") {
          for {
            topic  <- randomTopic
            group  <- randomGroup
            client <- randomClient

            producer <- KafkaTestUtils.makeProducer
            _ <-
              KafkaTestUtils.scheduledProduce(producer, topic, Schedule.fixed(50.millis).jittered).runDrain.forkScoped

            consumer <- KafkaTestUtils.makeConsumer(
                          client,
                          Some(group),
                          commitTimeout = 4.seconds,
                          rebalanceSafeCommits = true,
                          maxRebalanceDuration = 6.seconds,
                          groupProtocol = groupProtocol
                        )
            lastProcessedOffset <- Ref.make(0L)
            offset <- consumer
                        .plainStream(Subscription.topics(topic), Serde.string, Serde.string)
                        .mapZIO { record =>
                          for {
                            nr <- lastProcessedOffset.updateAndGet(_ + 1)
                            _  <- consumer.stopConsumption.when(nr == 10)
                          } yield record.offset
                        }
                        .aggregateAsync(Consumer.collectOffsets)
                        .mapZIO(_.commit)
                        .runDrain *>
                        consumer.committed(Set(new TopicPartition(topic, 0))).map(_.values.head)

            lastOffset <- lastProcessedOffset.get
          } yield assertTrue(offset.map(_.offset).contains(lastOffset))
        } @@ TestAspect.nonFlaky(2)
      ),
      suite("streamWithControl")(
        test("StreamControl.end must end streams while still processing commits") {
          val kvs = (1 to 100).toList.map(i => (s"key$i", s"msg$i"))
          for {
            group                   <- randomGroup
            client                  <- randomClient
            topic                   <- randomTopic
            _                       <- KafkaTestUtils.createCustomTopic(topic, partitionCount = 5)
            processedMessageOffsets <- Ref.make(Chunk.empty[(TopicPartition, Long)])
            results <- ZIO.scoped {
                         for {
                           stop <- Promise.make[Nothing, Unit]
                           consumer <- KafkaTestUtils.makeConsumer(
                                         client,
                                         Some(group),
                                         commitTimeout = 2.seconds, // Detect issues with commits earlier
                                         groupProtocol = groupProtocol
                                       )
                           producer <- KafkaTestUtils.makeProducer
                           control <-
                             consumer
                               .partitionedStreamWithControl[Any, String, String](
                                 Subscription.topics(topic),
                                 Serde.string,
                                 Serde.string
                               )
                           fiber <- control.stream
                                      .flatMapPar(Int.MaxValue) { case (tp, partitionStream) =>
                                        partitionStream.mapConcatZIO { record =>
                                          for {
                                            nr <- processedMessageOffsets
                                                    .updateAndGet(
                                                      _ :+ (tp -> record.offset.offset)
                                                    )
                                                    .map(_.size)
                                            _ <- stop.succeed(()).when(nr == 10)
                                          } yield Seq(record.offset)
                                        }
                                      }
                                      .aggregateAsync(Consumer.collectOffsets)
                                      .mapZIO(batch =>
                                        ZIO.logDebug("Starting batch commit") *> batch.commit
                                          .tapErrorCause(
                                            ZIO.logErrorCause(
                                              s"Error doing commit of batch ${batch.nextOffsets}",
                                              _
                                            )
                                          ) *> ZIO.logDebug("Commit done")
                                      )
                                      .runDrain
                                      .forkScoped
                           _ <- KafkaTestUtils.produceMany(producer, topic, kvs)
                           _ <- KafkaTestUtils
                                  .scheduledProduce(
                                    producer,
                                    topic,
                                    Schedule.fixed(500.millis).jittered
                                  )
                                  .runDrain
                                  .forkScoped
                           _                <- stop.await *> control.end *> fiber.join
                           processedOffsets <- processedMessageOffsets.get
                           latestProcessedOffsets =
                             processedOffsets.groupBy(_._1).map { case (tp, values) =>
                               tp -> values.map(_._2).maxOption.getOrElse(0L)
                             }
                           tps = processedOffsets.map { case (tp, _) => tp }.toSet
                           committedOffsets <- consumer.committed(tps)
                         } yield (latestProcessedOffsets, committedOffsets)
                       }
            (processedOffsets, committedOffsets) = results
          } yield assertTrue(processedOffsets.forall { case (tp, offset) =>
            committedOffsets.get(tp).flatMap(_.map(_.offset())).contains(offset + 1)
          })
        },
        test("runWithGracefulShutdown must end streams while still processing commits when being interrupted") {
          val kvs = (1 to 100).toList.map(i => (s"key$i", s"msg$i"))
          for {
            group                   <- randomGroup
            client                  <- randomClient
            topic                   <- randomTopic
            _                       <- KafkaTestUtils.createCustomTopic(topic, partitionCount = 5)
            processedMessageOffsets <- Ref.make(Chunk.empty[(TopicPartition, Long)])
            results <- ZIO.scoped {
                         for {
                           stop <- Promise.make[Nothing, Unit]
                           consumer <- KafkaTestUtils.makeConsumer(
                                         client,
                                         Some(group),
                                         commitTimeout = 2.seconds, // Detect issues with commits earlier
                                         groupProtocol = groupProtocol
                                       )
                           producer <- KafkaTestUtils.makeProducer
                           control <-
                             consumer
                               .partitionedStreamWithControl[Any, String, String](
                                 Subscription.topics(topic),
                                 Serde.string,
                                 Serde.string
                               )
                           fiber <- Consumer
                                      .runWithGracefulShutdown(control, 10.seconds) { stream =>
                                        stream
                                          .flatMapPar(Int.MaxValue) { case (tp, partitionStream) =>
                                            partitionStream.mapConcatZIO { record =>
                                              for {
                                                nr <- processedMessageOffsets
                                                        .updateAndGet(
                                                          _ :+ (tp -> record.offset.offset)
                                                        )
                                                        .map(_.size)
                                                _ <- stop.succeed(()).when(nr == 10)
                                              } yield Seq(record.offset)
                                            }
                                          }
                                          .transduce(Consumer.collectOffsets)
                                          .mapZIO { batch =>
                                            ZIO.logDebug("Starting batch commit") *> batch.commit
                                              .tapErrorCause(
                                                ZIO.logErrorCause(
                                                  s"Error doing commit of batch ${batch.nextOffsets}",
                                                  _
                                                )
                                              ) *> ZIO.logDebug("Commit done")
                                          }
                                          .runDrain
                                      }
                                      .forkScoped
                           _ <- KafkaTestUtils.produceMany(producer, topic, kvs)
                           _ <- KafkaTestUtils
                                  .scheduledProduce(
                                    producer,
                                    topic,
                                    Schedule.fixed(500.millis).jittered
                                  )
                                  .runDrain
                                  .forkScoped
                           _                <- stop.await *> fiber.interrupt
                           processedOffsets <- processedMessageOffsets.get
                           latestProcessedOffsets =
                             processedOffsets.groupBy(_._1).map { case (tp, values) =>
                               tp -> values.map(_._2).maxOption.getOrElse(0L)
                             }
                           tps = processedOffsets.map { case (tp, _) => tp }.toSet
                           committedOffsets <- consumer.committed(tps)
                         } yield (latestProcessedOffsets, committedOffsets)
                       }
            (processedOffsets, committedOffsets) = results
          } yield assertTrue(processedOffsets.forall { case (tp, offset) =>
            committedOffsets.get(tp).flatMap(_.map(_.offset())).contains(offset + 1)
          })
        },
        test("StreamControl.end can be called more than once") {
          val kvs = (1 to 100).toList.map(i => (s"key$i", s"msg$i"))
          for {
            group  <- randomGroup
            client <- randomClient
            topic  <- randomTopic
            _      <- KafkaTestUtils.createCustomTopic(topic, partitionCount = 5)
            _ <- ZIO.scoped {
                   for {
                     messagesReceived <- Promise.make[Nothing, Unit]
                     consumer <- KafkaTestUtils.makeConsumer(
                                   client,
                                   Some(group),
                                   commitTimeout = 2.seconds, // Detect issues with commits earlier
                                   groupProtocol = groupProtocol
                                 )
                     producer <- KafkaTestUtils.makeProducer
                     control <-
                       consumer
                         .partitionedStreamWithControl[Any, String, String](
                           Subscription.topics(topic),
                           Serde.string,
                           Serde.string
                         )
                     fiber <- control.stream
                                .flatMapPar(Int.MaxValue) { case (_, partitionStream) =>
                                  partitionStream.tap(_ => messagesReceived.succeed(()))
                                }
                                .runDrain
                                .forkScoped
                     _ <- KafkaTestUtils.produceMany(producer, topic, kvs)
                     _ <- KafkaTestUtils
                            .scheduledProduce(
                              producer,
                              topic,
                              Schedule.fixed(500.millis).jittered
                            )
                            .runDrain
                            .forkScoped
                     _ <- messagesReceived.await
                     _ <- control.end
                     _ <- control.end
                     _ <- fiber.join
                   } yield ()
                 }
          } yield assertCompletes
        },
        test("can stop one stream while keeping another one running") {
          val kvs = (1 to 5).toList.map(i => (s"key$i", s"msg$i"))
          for {
            topic1 <- randomTopic
            topic2 <- randomTopic
            client <- randomClient
            group  <- randomGroup

            producer <- KafkaTestUtils.makeProducer
            consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
            _        <- KafkaTestUtils.produceMany(producer, topic1, kvs)
            _        <- KafkaTestUtils.produceMany(producer, topic2, kvs)
            _ <- ZIO.scoped {
                   for {
                     stream1Started <- Promise.make[Nothing, Unit]
                     stream1Done    <- Promise.make[Nothing, Unit]
                     stream1Control <- consumer
                                         .plainStreamWithControl(
                                           Subscription.topics(topic1),
                                           Serde.string,
                                           Serde.string
                                         )
                     stream1Fiber <- ZIO.logAnnotate("stream", "1") {
                                       stream1Control.stream
                                         .tap(_ => stream1Started.succeed(()))
                                         .zipWithIndex
                                         .map(_._2)
                                         .runDrain
                                         .tapErrorCause(c => ZIO.logErrorCause("Stream 1 failed", c))
                                         .ensuring(stream1Done.succeed(()))
                                         .forkScoped
                                     }
                     _ <- stream1Started.await
                     stream2Control <- consumer
                                         .plainStreamWithControl(
                                           Subscription.topics(topic2),
                                           Serde.string,
                                           Serde.string
                                         )
                     _ <- ZIO.logAnnotate("stream", "2") {
                            stream2Control.stream.zipWithIndex
                              .map(_._2)
                              .tap(count => stream1Control.end.when(count == 4))
                              .runDrain
                              .tapErrorCause(c => ZIO.logErrorCause("Stream 2 failed", c))
                              .forkScoped
                          }
                     _ <- stream1Fiber.await
                     _ <- KafkaTestUtils.produceMany(producer, topic1, kvs)
                     _ <- stream1Done.await
                            .tapErrorCause(c => ZIO.logErrorCause("Stream 1 await failed", c))
                   } yield ()
                 }
          } yield assertCompletes
        }
      ),
      test("does not consume newly assigned partitions when rebalancing during a graceful shutdown") {
        /*
        Test outline:
        - Consumer 1 consumes some records
        - Consumer 1 starts graceful shutdown but holds up ending the stream
        - Consumer 2 joins
        - Consumer 1 goes through the rebalance
        - Consumer 2 gets assigned partitions
        - Consumer 1 stops holding up ending the stream
        - Consumer 1 may get assigned new partitions, but those should not be consumed
         */
        for {
          topic1         <- randomTopic
          partitionCount <- ZIO.randomWith(_.nextIntBetween(2, 10))
          client1        <- randomClient
          client2        <- randomClient
          group          <- randomGroup

          producer             <- KafkaTestUtils.makeProducer
          consumer1Diagnostics <- SlidingDiagnostics.make[DiagnosticEvent](1024)
          consumer1 <- KafkaTestUtils.makeConsumer(
                         client1,
                         Some(group),
                         diagnostics = consumer1Diagnostics,
                         groupProtocol = groupProtocol
                       )
          consumer2 <- KafkaTestUtils.makeConsumer(client2, Some(group), groupProtocol = groupProtocol)
          _         <- KafkaTestUtils.createCustomTopic(topic1, partitionCount = partitionCount)
          _ <- KafkaTestUtils.scheduledProduce(producer, topic1, Schedule.spaced(100.millis)).runDrain.forkScoped
          stream1PartitionsAssignedValue <-
            ZIO.scoped {
              for {
                stream1Started <- Promise.make[Nothing, Unit]
                stream2Started <- Promise.make[Nothing, Unit]
                stream1Control <- ZIO.logAnnotate("stream", "1") {
                                    consumer1
                                      .partitionedStreamWithControl(
                                        Subscription.topics(topic1),
                                        Serde.string,
                                        Serde.string
                                      )
                                  }
                stream1PartitionsAssigned <- Ref.make(0)
                stream1Fiber <-
                  ZIO.logAnnotate("stream", "1") {
                    stream1Control.stream
                      .flatMapPar(Int.MaxValue) { case (_, partitionStream) =>
                        ZStream.fromZIO(stream1PartitionsAssigned.update(_ + 1)) *>
                          partitionStream.map(_.offset)
                      }
                      .aggregateAsync(Consumer.collectOffsets)
                      .mapZIO(offsetBatch =>
                        stream1Started.succeed(()) *>
                          offsetBatch.commit.repeatUntilZIO(_ =>
                            stream2Started.isDone
                          ) // Somewhat artificial condition, to simulate that consumer1 is still processing records. We need to keep committing to drive polling
                      )
                      .runDrain
                      .tapErrorCause(c => ZIO.logErrorCause("Stream 1 failed", c))
                      .forkScoped
                  }
                _ <- stream1Started.await
                _ <- ZIO.logDebug("Consumer 1 started")
                stream2Control <- ZIO.logAnnotate("stream", "2") {
                                    consumer2
                                      .plainStreamWithControl(
                                        Subscription.topics(topic1),
                                        Serde.string,
                                        Serde.string
                                      )
                                  }
                _ <- ZIO.logDebug("Consumer 1 start of graceful shutdown")
                _ <- stream1Control.end
                _ <- ZIO.logAnnotate("stream", "2") {
                       stream2Control.stream
                         .tap(_ => stream2Started.succeed(()))
                         .runDrain
                         .tapErrorCause(c => ZIO.logErrorCause("Stream 2 failed", c))
                         .forkScoped
                     }
                _                              <- ZIO.logDebug("Waiting for consumer 1 to end")
                _                              <- stream1Fiber.join
                stream1PartitionsAssignedValue <- stream1PartitionsAssigned.get
              } yield stream1PartitionsAssignedValue
            }
          nrConsumer1Rebalances <- consumer1Diagnostics.queue.takeAll.map(_.collect {
                                     case e: DiagnosticEvent.Rebalance => e
                                   }.size)
        } yield assertTrue(nrConsumer1Rebalances >= 2 && stream1PartitionsAssignedValue == partitionCount)
      },
      test("a slow producer does not interrupt the stream") {
        ZIO.scoped {
          for {
            topic    <- randomTopic
            group    <- randomGroup
            clientId <- randomClient
            _        <- KafkaTestUtils.createCustomTopic(topic)

            // A slow producer
            producer <- KafkaTestUtils.makeProducer
            _        <- KafkaTestUtils.scheduledProduce(producer, topic, Schedule.fixed(1.second)).runDrain.forkScoped

            settings <- KafkaTestUtils.consumerSettings(
                          clientId = clientId,
                          groupId = Some(group),
                          maxPollInterval = 300.millis,
                          groupProtocol = groupProtocol
                        )
            consumer <- Consumer.make(settings.withPollTimeout(50.millis))
            consumed <- consumer
                          .plainStream(Subscription.topics(topic), Serde.string, Serde.string)
                          .take(2)
                          .runCollect
          } yield assertTrue(consumed.size == 2)
        }
      },
      test("offset batching collects the latest offset for all partitions") {
        val nrMessages     = 50
        val partitionCount = 5

        for {
          // Produce messages on several partitions
          topic  <- randomTopic
          group  <- randomGroup
          client <- randomClient

          _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          producer <- KafkaTestUtils.makeProducer
          _ <- ZIO.foreachDiscard(1 to nrMessages) { i =>
                 KafkaTestUtils.produceMany(
                   producer,
                   topic,
                   partition = i % partitionCount,
                   kvs = List(s"key$i" -> s"msg$i")
                 )
               }

          // Consume messages
          subscription = Subscription.topics(topic)
          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          _ <- consumer
                 .partitionedStream(subscription, Serde.string, Serde.string)
                 .flatMapPar(partitionCount)(_._2.map(_.offset))
                 .take(nrMessages.toLong)
                 .transduce(Consumer.collectOffsets)
                 .take(1)
                 .mapZIO(_.commit)
                 .runDrain
          offsets <- consumer.committed((0 until partitionCount).map(new TopicPartition(topic, _)).toSet)
        } yield assert(offsets.values.map(_.map(_.offset)))(forall(isSome(equalTo(nrMessages.toLong / partitionCount))))
      },
      test("commits an offset with leader epoch") {
        for {
          topic  <- randomTopic
          group  <- randomGroup
          client <- randomClient

          _        <- KafkaTestUtils.createCustomTopic(topic)
          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceOne(producer, topic, "key", "msg")

          // Consume messages
          subscription = Subscription.topics(topic)
          consumer         <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          recordedEpochRef <- Ref.make[Option[Int]](None)
          _ <- consumer
                 .plainStream(subscription, Serde.string, Serde.string)
                 .mapZIO { record =>
                   val epoch = record.record.leaderEpoch().toScala.map(Int.unbox)
                   recordedEpochRef.set(epoch).as(record.offset)
                 }
                 .take(1)
                 .transduce(Consumer.collectOffsets)
                 .take(1)
                 .mapZIO(_.commit)
                 .runDrain
          offsets       <- consumer.committed(Set(new TopicPartition(topic, 0)))
          recordedEpoch <- recordedEpochRef.get
          committedEpoch = offsets.values.headOption.flatten.flatMap { om =>
                             om.leaderEpoch().toScala.map(Int.unbox)
                           }
        } yield assertTrue(
          committedEpoch.exists(_ >= 0),
          recordedEpoch == committedEpoch
        )
      },
      test("commits an offset with metadata") {
        for {
          topic    <- randomTopic
          group    <- randomGroup
          metadata <- randomThing("metadata")
          client   <- randomClient

          _        <- KafkaTestUtils.createCustomTopic(topic)
          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceOne(producer, topic, "key", "msg")

          // Consume messages
          subscription = Subscription.topics(topic)
          consumer <- KafkaTestUtils.makeConsumer(client, Some(group), groupProtocol = groupProtocol)
          _ <- consumer
                 .partitionedStream(subscription, Serde.string, Serde.string)
                 .flatMap(_._2.map(_.offset.withMetadata(metadata)))
                 .take(1)
                 .transduce(Consumer.collectOffsets)
                 .take(1)
                 .mapZIO(_.commit)
                 .runDrain
          offsets <- consumer.committed(Set(new TopicPartition(topic, 0)))
        } yield assert(offsets.values.headOption.flatten.map(_.metadata))(isSome(equalTo(metadata)))
      },
      test("access to the java consumer must be fair") {
        val kvs = (1 to 10).toList.map(i => (s"key$i", s"msg$i"))

        val expectedResult = (0 to 9).toList.map(i => i.toLong -> i.toLong)

        for {
          topic  <- randomTopic
          client <- randomClient
          group  <- randomGroup

          producer <- KafkaTestUtils.makeProducer
          _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

          committedOffsetRef <- Ref.make(Seq.empty[(Long, Long)])
          topicPartition = new TopicPartition(topic, 0)

          consumer <-
            KafkaTestUtils.makeConsumer(client, Some(group), commitTimeout = 2.seconds, groupProtocol = groupProtocol)
          _ <- consumer
                 .plainStream(Subscription.Topics(Set(topic)), Serde.string, Serde.string)
                 .take(10)
                 .map(_.offset)
                 .mapZIO(offsetBatch =>
                   consumer
                     .committed(Set(topicPartition))
                     .flatMap(offset =>
                       committedOffsetRef.update(map =>
                         map :+ (offsetBatch.offset -> offset(topicPartition).map(_.offset()).getOrElse(0L))
                       ) *> offsetBatch.commit
                     )
                 )
                 .runDrain
          offsets <- committedOffsetRef.get
        } yield assert(offsets)(equalTo(expectedResult))
      } @@ TestAspect.timeout(20.seconds),
      test("handle rebalancing by completing topic-partition streams") {
        val partitionCount = 6 // Must be even and strictly positive

        for {
          // Produce messages on several partitions
          topic   <- randomTopic
          group   <- randomGroup
          client1 <- randomClient
          client2 <- randomClient

          _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          producer <- KafkaTestUtils.makeProducer
          _ <- ZIO
                 .foreachDiscard(0 until partitionCount) { p =>
                   KafkaTestUtils.produceOne(producer, topic, p, "key", "msg")
                 }
                 .forever
                 .forkScoped

          consumer1 <- KafkaTestUtils.makeConsumer(client1, Some(group), groupProtocol = groupProtocol)
          consumer2 <- KafkaTestUtils.makeConsumer(client2, Some(group), groupProtocol = groupProtocol)

          // Consume messages
          subscription = Subscription.topics(topic)
          assignedPartitionsRef <- Ref.make(Set.empty[Int]) // Set of partition numbers
          // Create a Promise to signal when consumer1 has processed half the partitions
          consumer1Ready <- Promise.make[Nothing, Unit]
          consumer1Fib <- consumer1
                            .partitionedStream(subscription, Serde.string, Serde.string)
                            .flatMapPar(partitionCount) { case (tp, partition) =>
                              ZStream
                                .fromZIO(
                                  consumer1Ready
                                    .succeed(())
                                    .whenZIO(
                                      assignedPartitionsRef
                                        .updateAndGet(_ + tp.partition())
                                        .map(_.size >= (partitionCount / 2))
                                    ) *>
                                    partition.runDrain
                                )
                                .as(tp)
                            }
                            .take(partitionCount.toLong / 2)
                            .runDrain
                            .fork
          _ <- consumer1Ready.await
          consumer2Fib <- consumer2
                            .partitionedStream(subscription, Serde.string, Serde.string)
                            .take(partitionCount.toLong / 2)
                            .runDrain
                            .fork
          _ <- consumer1Fib.join
          _ <- consumer2Fib.join
        } yield assertCompletes
      },
      test("produce diagnostic events when rebalancing") {
        val nrMessages     = 50
        val partitionCount = 6

        ZIO.scoped {
          for {
            diagnostics <- SlidingDiagnostics.make[DiagnosticEvent]()

            // Produce messages on several partitions
            topic   <- randomTopic
            group   <- randomGroup
            client1 <- randomClient
            client2 <- randomClient

            _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
            producer <- KafkaTestUtils.makeProducer
            _ <- ZIO.foreachDiscard(1 to nrMessages) { i =>
                   KafkaTestUtils
                     .produceMany(producer, topic, partition = i % partitionCount, kvs = List(s"key$i" -> s"msg$i"))
                 }

            consumer1 <- KafkaTestUtils.makeConsumer(
                           client1,
                           Some(group),
                           diagnostics = diagnostics,
                           groupProtocol = groupProtocol
                         )
            consumer2 <- KafkaTestUtils.makeConsumer(client2, Some(group), groupProtocol = groupProtocol)

            // Consume messages
            subscription = Subscription.topics(topic)
            consumer1Ready        <- Promise.make[Nothing, Unit]
            assignedPartitionsRef <- Ref.make(Set.empty[Int]) // Set of partition numbers
            consumer1Fib <- consumer1
                              .partitionedStream(subscription, Serde.string, Serde.string)
                              .flatMapPar(partitionCount) { case (tp, partition) =>
                                ZStream
                                  .fromZIO(
                                    consumer1Ready
                                      .succeed(())
                                      .whenZIO(
                                        assignedPartitionsRef
                                          .updateAndGet(_ + tp.partition())
                                          .map(_.size >= (partitionCount / 2))
                                      ) *>
                                      partition.runDrain
                                  )
                                  .as(tp)
                              }
                              .take(partitionCount.toLong / 2)
                              .runDrain
                              .fork
            diagnosticStream <- ZStream
                                  .fromQueue(diagnostics.queue)
                                  .collect { case rebalance: DiagnosticEvent.Rebalance => rebalance }
                                  .runCollect
                                  .fork
            _ <- consumer1Ready.await
            consumer2Fib <- consumer2
                              .partitionedStream(subscription, Serde.string, Serde.string)
                              .take(partitionCount.toLong / 2)
                              .runDrain
                              .fork
            _ <- consumer1Fib.join
            _ <- consumer2Fib.join
          } yield diagnosticStream.join
        }.flatten
          .map(diagnosticEvents => assert(diagnosticEvents.size)(isGreaterThanEqualTo(2)))
      },
      test("external commits are used when rebalanceSafeCommits is enabled") {

        /*
         * Outline of this test
         *   - A producer generates some messages on every partition of a topic (2 partitions),
         *   - Consumer 1 starts reading from the topic. It is the only consumer so it handles all partitions. This
         *     consumer has `rebalanceSafeCommits` enabled. It does not commit offsets, but it does register external
         *     commits (it does not actually commit anywhere). In addition, we set `maxRebalanceDuration` to 20 seconds.
         *   - After a few messages consumer 2 is started and a rebalance starts.
         *   - We measure the duration of the rebalance in consumer 1.
         *
         * When the rebalance finishes immediately (<= 2s), we know that the external commits were used. If it finishes
         * in `maxRebalanceDuration` (20s here), we know that the external commits were not used.
         */
        val partitionCount = 2

        def makeConsumer(
          clientId: String,
          groupId: String,
          rebalanceSafeCommits: Boolean,
          diagnostics: ConsumerDiagnostics
        ): ZIO[Scope with Kafka, Throwable, Consumer] =
          for {
            settings <- KafkaTestUtils.consumerSettings(
                          clientId = clientId,
                          groupId = Some(groupId),
                          `max.poll.records` = 1,
                          rebalanceSafeCommits = rebalanceSafeCommits,
                          maxRebalanceDuration = 20.seconds,
                          commitTimeout = 1.second,
                          diagnostics = diagnostics,
                          groupProtocol = groupProtocol
                        )
            consumer <- Consumer.make(settings)
          } yield consumer

        for {
          topic <- randomTopic
          subscription = Subscription.topics(topic)
          clientId1 <- randomClient
          clientId2 <- randomClient
          groupId   <- randomGroup
          _         <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          // Produce one message to all partitions, every 500 ms
          producer <- KafkaTestUtils.makeProducer
          pFib <- ZStream
                    .fromSchedule(Schedule.fixed(500.millis))
                    .mapZIO { i =>
                      ZIO.foreachDiscard(0 until partitionCount) { p =>
                        KafkaTestUtils.produceMany(producer, topic, p, Seq((s"key-$p-$i", s"msg-$p-$i")))
                      }
                    }
                    .runDrain
                    .fork
          _                       <- ZIO.logDebug("Starting consumer 1")
          rebalanceEndTimePromise <- Promise.make[Nothing, Instant]

          c1Diagnostics = new ConsumerDiagnostics {
                            private var rebalanceCount = 0
                            override def emit(event: => DiagnosticEvent): UIO[Unit] = {
                              if (event.isInstanceOf[DiagnosticEvent.Rebalance]) rebalanceCount += 1
                              event match {
                                case r: DiagnosticEvent.Rebalance if rebalanceCount == 2 =>
                                  ZIO.logDebug(s"Rebalance $rebalanceCount finished: $r") *>
                                    Clock.instant.flatMap(rebalanceEndTimePromise.succeed).unit
                                case r: DiagnosticEvent.Rebalance =>
                                  ZIO.logDebug(s"Rebalance $rebalanceCount finished: $r")
                                case _ => ZIO.unit
                              }
                            }
                          }
          c1             <- makeConsumer(clientId1, groupId, rebalanceSafeCommits = true, c1Diagnostics)
          c1Started      <- Promise.make[Nothing, Unit]
          c1Offsets      <- Ref.make(Chunk.empty[Offset])
          stream1Control <- c1.plainStreamWithControl(subscription, Serde.string, Serde.string)
          c1Fib <-
            ZIO
              .logAnnotate("consumer", "1") {
                // When the stream ends, the topic subscription ends as well. Because of that the consumer
                // shuts down and commits are no longer possible. Therefore, we signal the second consumer in
                // such a way that it doesn't close the stream.
                stream1Control.stream.tap { record =>
                  for {
                    _ <-
                      ZIO.logDebug(
                        s"Received record with offset ${record.partition}:${record.offset.offset} and key ${record.key}"
                      )
                    // Signal that consumer 2 can start when a record was seen for every partition.
                    offsets <- c1Offsets.updateAndGet(_ :+ record.offset)
                    _       <- c1Started.succeed(()).when(offsets.map(_.partition).toSet.size == partitionCount)
                    // Register an external commit (which we're not actually doing 😀)
                    _ <- c1.registerExternalCommits(OffsetBatch(record.offset)).unit
                    _ <-
                      ZIO.logDebug(
                        s"External commit registered for offset ${record.partition}:${record.offset.offset} and key ${record.key}"
                      )
                  } yield ()
                }.runDrain
              }
              .fork
          _              <- c1Started.await
          _              <- ZIO.logDebug("Starting consumer 2")
          c2             <- makeConsumer(clientId2, groupId, rebalanceSafeCommits = false, Diagnostics.NoOp)
          stream2Control <- c2.plainStreamWithControl(subscription, Serde.string, Serde.string)
          c2Fib <- ZIO
                     .logAnnotate("consumer", "2") {
                       stream2Control.stream.tap(msg => ZIO.logDebug(s"Received ${msg.key}")).runDrain *> Clock.instant
                     }
                     .fork
          _                  <- ZIO.logDebug("Waiting for rebalance to end")
          rebalanceEndTime   <- rebalanceEndTimePromise.await
          _                  <- pFib.interrupt *> stream1Control.end *> stream2Control.end *> c1Fib.join
          rebalanceStartTime <- c2Fib.join
          rebalanceDuration = Duration
                                .fromInterval(rebalanceStartTime, rebalanceEndTime)
                                .truncatedTo(ChronoUnit.SECONDS)
                                .getSeconds
                                .toInt
          _ <- ZIO.logDebug(s"Rebalance took $rebalanceDuration seconds")
        } yield assertTrue(rebalanceDuration <= 2)
      } @@ timeout(30.seconds),
      test("partitions for topic doesn't fail if doesn't exist") {
        for {
          topic  <- randomTopic
          group  <- randomGroup
          client <- randomClient
          consumer <- KafkaTestUtils.makeConsumer(
                        client,
                        Some(group),
                        allowAutoCreateTopics = false,
                        groupProtocol = groupProtocol
                      )
          partitions <- consumer.partitionsFor(topic)
        } yield assert(partitions)(isEmpty)
      },
      // Test backported from fs2-kafka: https://github.com/fd4s/fs2-kafka/blob/1bd0c1f3d46b543277fce1a3cc743154c162ef09/modules/core/src/test/scala/fs2/kafka/KafkaConsumerSpec.scala#L592
      test("should close old stream during rebalancing under load") {
        val nrMessages   = 50000
        val nrPartitions = 3
        val partitions   = (0 until nrPartitions).toList
        val waitTimeout  = 15.seconds

        final case class ValidAssignmentsNotSeen(instances: Set[Int], st: String)
            extends RuntimeException(s"Valid assignment not seen for instances $instances: $st")

        def run(consumer: Consumer, instance: Int, topic: String, allAssignments: Ref[Map[Int, List[Int]]]) =
          ZIO.logAnnotate("consumer", instance.toString) {
            val subscription = Subscription.topics(topic)
            consumer
              .partitionedStream(subscription, Serde.string, Serde.string)
              .flatMapPar(Int.MaxValue) { case (tp, partStream) =>
                val registerAssignment = ZStream.logDebug(s"Registering partition ${tp.partition()}") *>
                  ZStream.fromZIO {
                    allAssignments.update { current =>
                      current.get(instance) match {
                        case Some(currentList) => current.updated(instance, currentList :+ tp.partition())
                        case None              => current.updated(instance, List(tp.partition()))
                      }
                    }
                  }
                val deregisterAssignment = ZStream.logDebug(s"Deregistering partition ${tp.partition()}") *>
                  ZStream.finalizer {
                    allAssignments.update { current =>
                      current.get(instance) match {
                        case Some(currentList) =>
                          val idx = currentList.indexOf(tp.partition())
                          if (idx != -1) current.updated(instance, currentList.patch(idx, Nil, 1))
                          else current
                        case None => current
                      }
                    }
                  }

                (registerAssignment *> deregisterAssignment *> partStream).drain
              }
              .runDrain
          }

        // Check every 30 millis (for at most 15 seconds) that the following condition holds:
        // - all instances are assigned to a partition,
        // - each instance has a partition assigned,
        // - all partitions are assigned.
        // Fail when the condition is not observed.
        def checkAssignments(allAssignments: Ref[Map[Int, List[Int]]])(instances: Set[Int]) =
          ZStream
            .repeatZIOWithSchedule(allAssignments.get, Schedule.spaced(30.millis))
            .filter { state =>
              state.keySet == instances &&
              instances.forall(instance => state.get(instance).exists(_.nonEmpty)) &&
              state.values.toList.flatten.sorted == partitions
            }
            .runHead
            .timeout(waitTimeout)
            .someOrElseZIO(allAssignments.get.map(as => ValidAssignmentsNotSeen(instances, as.toString)).flip)

        def makeConsumer(client: String, group: String): ZIO[Scope & Kafka, Throwable, Consumer] =
          KafkaTestUtils.makeConsumer(
            client,
            Some(group),
            offsetRetrieval = OffsetRetrieval.Auto(reset = AutoOffsetStrategy.Earliest),
            groupProtocol = groupProtocol
          )

        for {
          // Produce messages on several partitions
          topic     <- randomTopic
          group     <- randomGroup
          client1   <- randomThing("client-1")
          client2   <- randomThing("client-2")
          client3   <- randomThing("client-3")
          consumer1 <- makeConsumer(client1, group)
          consumer2 <- makeConsumer(client2, group)
          consumer3 <- makeConsumer(client3, group)

          _        <- KafkaTestUtils.createCustomTopic(topic, nrPartitions)
          producer <- KafkaTestUtils.makeProducer
          _ <- KafkaTestUtils
                 .produceMany(producer, topic, kvs = (0 until nrMessages).map(n => s"key-$n" -> s"value->$n"))
                 .repeat(Schedule.spaced(10.millis))
                 .forkScoped

          allAssignments <- Ref.make(Map.empty[Int, List[Int]])
          check = checkAssignments(allAssignments)(_)
          fiber0 <- run(consumer1, 0, topic, allAssignments).fork
          _      <- check(Set(0))
          fiber1 <- run(consumer2, 1, topic, allAssignments).fork
          _      <- check(Set(0, 1))
          fiber2 <- run(consumer3, 2, topic, allAssignments).fork
          _      <- check(Set(0, 1, 2))
          _      <- fiber2.interrupt
          _      <- allAssignments.update(_ - 2)
          _      <- check(Set(0, 1))
          _      <- fiber1.interrupt
          _      <- allAssignments.update(_ - 1)
          _      <- check(Set(0))
          _      <- fiber0.interrupt
        } yield assertCompletes
      },
      test("running streams don't stall after a poll timeout") {
        for {
          topic    <- randomTopic
          clientId <- randomClient
          _        <- KafkaTestUtils.createCustomTopic(topic)
          settings <- KafkaTestUtils
                        .consumerSettings(clientId, groupProtocol = groupProtocol)
                        .map(_.withPollTimeout(50.millis))
          producer   <- KafkaTestUtils.makeProducer
          _          <- KafkaTestUtils.produceOne(producer, topic, "key1", "message1")
          recordsOut <- Queue.unbounded[Unit]
          consumer   <- Consumer.make(settings)
          _ <- consumer
                 .plainStream(Subscription.manual(topic -> 0), Serde.string, Serde.string)
                 .tap(r => ZIO.logDebug(r.toString))
                 .foreach(_ => recordsOut.offer(()))
                 .forkScoped
          _ <- recordsOut.take       // first record consumed
          _ <- ZIO.sleep(200.millis) // wait for `pollTimeout`
          _ <- KafkaTestUtils.produceOne(producer, topic, "key2", "message2")
          _ <- recordsOut.take
        } yield assertCompletes
      },
      suite("issue #856")(
        test(
          "Booting a Consumer to do something else than consuming should not fail with a timeout exception"
        ) {
          def test(diagnostics: ConsumerDiagnostics) =
            for {
              clientId <- randomClient
              settings <- KafkaTestUtils.consumerSettings(
                            clientId = clientId,
                            maxPollInterval = 500.millis,
                            diagnostics = diagnostics,
                            groupProtocol = groupProtocol
                          )
              _ <- Consumer.make(settings)
              _ <- ZIO.sleep(1.second)
            } yield assertCompletes

          for {
            diagnostics <- SlidingDiagnostics.make[DiagnosticEvent](1000)
            testResult <- ZIO.scoped {
                            test(diagnostics)
                          }
            finalizationEvents <- diagnostics.queue.takeAll.map(_.filter(_.isFinalizationEvent))
          } yield testResult && assert(finalizationEvents)(hasSameElements(Chunk(ConsumerFinalized)))
        },
        suite(
          "Ordering of finalizers matters. If subscriptions are finalized after the runloop, it creates a deadlock"
        )(
          test("When not consuming, the Runloop is not started so only the Consumer is finalized") {
            def test(diagnostics: ConsumerDiagnostics): ZIO[Scope & Kafka, Throwable, TestResult] =
              for {
                clientId <- randomClient
                settings <- KafkaTestUtils.consumerSettings(
                              clientId = clientId,
                              diagnostics = diagnostics,
                              groupProtocol = groupProtocol
                            )
                _ <- Consumer.make(settings)
              } yield assertCompletes

            for {
              diagnostics <- SlidingDiagnostics.make[DiagnosticEvent](1000)
              testResult <- ZIO.scoped {
                              test(diagnostics)
                            }
              finalizationEvents <- diagnostics.queue.takeAll.map(_.filter(_.isFinalizationEvent))
            } yield testResult && assert(finalizationEvents)(hasSameElements(Chunk(ConsumerFinalized)))
          },
          test("When consuming, the Runloop is started. The finalization orders matters to avoid a deadlock") {
            // This test ensures that we're not inadvertently introducing a deadlock by changing the order of finalizers.

            def test(diagnostics: ConsumerDiagnostics): ZIO[Scope & Kafka, Throwable, TestResult] =
              for {
                clientId <- randomClient
                topic    <- randomTopic

                producer <- KafkaTestUtils.makeProducer
                _        <- KafkaTestUtils.produceOne(producer, topic, "key1", "message1")

                settings <- KafkaTestUtils.consumerSettings(
                              clientId = clientId,
                              diagnostics = diagnostics,
                              groupProtocol = groupProtocol
                            )
                consumer <- Consumer.make(settings)
                // Starting a consumption session to start the Runloop.
                consumed0 <- consumer
                               .plainStream(Subscription.manual(topic -> 0), Serde.string, Serde.string)
                               .take(1)
                               .runCount
                consumed1 <- consumer
                               .plainStream(Subscription.manual(topic -> 0), Serde.string, Serde.string)
                               .take(1)
                               .runCount
              } yield assert(consumed0)(equalTo(1L)) && assert(consumed1)(equalTo(1L))

            for {
              diagnostics <- SlidingDiagnostics.make[DiagnosticEvent](1000)
              testResult <- ZIO.scoped {
                              test(diagnostics)
                            }
              finalizationEvents <- diagnostics.queue.takeAll.map(_.filter(_.isFinalizationEvent))
            } yield testResult && assert(finalizationEvents)(
              // The order is very important.
              // The subscription must be finalized before the runloop, otherwise it creates a deadlock.
              equalTo(
                Chunk(
                  SubscriptionFinalized,
                  SubscriptionFinalized,
                  RunloopFinalized,
                  ConsumerFinalized
                )
              )
            )
          },
          test(
            "it's possible to start a new consumption session from a Consumer that had a consumption session stopped previously"
          ) {
            val numberOfMessages: Int           = 100000
            val messagesToConsumeBeforeStop     = 1000 // Adjust this threshold as needed
            val kvs: Iterable[(String, String)] = Iterable.tabulate(numberOfMessages)(i => (s"key-$i", s"msg-$i"))

            def test(diagnostics: ConsumerDiagnostics): ZIO[Scope & Kafka, Throwable, TestResult] =
              for {
                clientId <- randomClient
                topic    <- randomTopic

                producer <- KafkaTestUtils.makeProducer
                _        <- KafkaTestUtils.produceMany(producer, topic, kvs)

                settings <- KafkaTestUtils.consumerSettings(
                              clientId = clientId,
                              diagnostics = diagnostics,
                              groupProtocol = groupProtocol
                            )
                consumer <- Consumer.make(settings)
                // Create a Ref to track messages consumed and a Promise to signal when to stop consumption
                messagesConsumedRef <- Ref.make(0)
                stopPromise         <- Promise.make[Nothing, Unit]
                // Starting a consumption session to start the Runloop.
                fiber <- consumer
                           .plainStream(Subscription.manual(topic -> 0), Serde.string, Serde.string)
                           .mapZIO { _ =>
                             messagesConsumedRef.updateAndGet(_ + 1).flatMap { count =>
                               if (count >= messagesToConsumeBeforeStop) stopPromise.succeed(()).as(1L)
                               else ZIO.succeed(1L)
                             }
                           }
                           .take(numberOfMessages.toLong)
                           .runSum
                           .forkScoped

                // Wait for the consumption to reach the desired threshold
                _         <- stopPromise.await
                _         <- consumer.stopConsumption
                consumed0 <- fiber.join
                _         <- ZIO.logDebug(s"consumed0: $consumed0")

                consumed1 <- consumer
                               .plainStream(Subscription.manual(topic -> 0), Serde.string, Serde.string)
                               .take(numberOfMessages.toLong)
                               .runCount
              } yield assert(consumed0)(isGreaterThan(0L) && isLessThan(numberOfMessages.toLong)) &&
                assert(consumed1)(equalTo(numberOfMessages.toLong))

            for {
              diagnostics <- SlidingDiagnostics.make[DiagnosticEvent](1000)
              testResult <- ZIO.scoped {
                              test(diagnostics)
                            }
              finalizationEvents <- diagnostics.queue.takeAll.map(_.filter(_.isFinalizationEvent))
            } yield testResult && assert(finalizationEvents)(
              // The order is very important.
              // The subscription must be finalized before the runloop, otherwise it creates a deadlock.
              equalTo(
                Chunk(
                  SubscriptionFinalized,
                  RunloopFinalized,
                  ConsumerFinalized
                )
              )
            )
          }
        )
      ),
      test("issue #1859") {
        // Outline of this test
        // - Start consumer A on a topic with 2 partitions
        // - Start consumer B, one partition goes to A
        // - Stop consumer B, partition moves back to A
        // - Send some test records
        // - Verify that the partition assignment is correctly handled by asserting that the test records
        //   are only consumed once
        val partitionCount      = 2
        val recordsPerPartition = 5
        for {
          topic    <- randomTopic
          clientId <- randomClient
          groupId  <- randomClient
          _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount = partitionCount)
          // RebalanceSafeCommits is required, if rebalances come faster than the consumers can commit,
          // consumer A will re-consume records from the partition that went to consumer B.
          settings <- KafkaTestUtils
                        .consumerSettings(clientId, Some(groupId), groupProtocol = groupProtocol)
                        .map(_.withPollTimeout(100.millis).withRebalanceSafeCommits(true))

          producer <- KafkaTestUtils.makeProducer
          // Put a filler record on each partition, these records don't count for the validation
          produceFillerRecords =
            ZIO.foreachDiscard(0 until partitionCount) { p =>
              producer.produce(new ProducerRecord(topic, p, "filler", "filler"), Serde.string, Serde.string)
            }

          aReceived <- Ref.make(Map.empty[String, Int])
          bReceived <- Ref.make(Map.empty[String, Int])

          startConsumer = (name: String, started: Promise[Nothing, Unit], received: Ref[Map[String, Int]]) =>
                            ZIO.logAnnotate("consumer", name) {
                              for {
                                c <- Consumer.make(settings)
                                _ <- c.plainStream(Subscription.topics(topic), Serde.string, Serde.string)
                                       .tap(r => ZIO.logDebug(s"Consumed a record ${r.value}"))
                                       .mapZIO { r =>
                                         started.succeed(()) *>
                                           received
                                             .update(m => m.updated(r.value, m.getOrElse(r.value, 0) + 1))
                                             .when(r.value != "filler") *>
                                           r.offset.commit.as(r)
                                       }
                                       .runDrain
                              } yield ()
                            }

          aStarted <- Promise.make[Nothing, Unit]
          _        <- ZIO.logDebug("--- A starts, both partitions to A")
          a        <- startConsumer("A", aStarted, aReceived).fork
          _        <- produceFillerRecords.delay(500.millis).repeatUntilZIO(_ => aStarted.isDone)
          _        <- ZIO.logDebug("--- B joins, one partition moves from A to B")
          bStarted <- Promise.make[Nothing, Unit]
          _ <- ZIO.scoped {
                 startConsumer("B", bStarted, bReceived).forkScoped <*
                   produceFillerRecords.delay(500.millis).repeatUntilZIO(_ => bStarted.isDone) <*
                   ZIO.logDebug("--- B leaves, the partition comes back to A")
               }
          // Produce the test records
          _ <- ZIO.foreachDiscard(0 until partitionCount) { p =>
                 ZIO.foreachDiscard(1 to recordsPerPartition) { i =>
                   producer.produce(new ProducerRecord(topic, p, s"p$p-$i", s"p$p-$i"), Serde.string, Serde.string)
                 }
               }
          recordCount = partitionCount * recordsPerPartition
          _  <- aReceived.get.delay(100.millis).repeatUntil(_.size >= recordCount).timeout(20.seconds)
          ar <- aReceived.get
          br <- bReceived.get
          _  <- a.interrupt
        } yield assertTrue(
          ar.size == 10,
          ar.values.forall(_ == 1),
          br.isEmpty
        )
      } @@ nonFlaky(2)
    )

  // Tests for a specific group protocol, or tests that don't do rebalances at all.
  private val otherSuite =
    suite("other suite")(
      suite("OffsetRetrieval.Manual#toExternal")(
        test("converts Manual to External") {
          val tp1 = new TopicPartition("topic1", 0)
          val tp2 = new TopicPartition("topic2", 1)
          val tps = Set(tp1, tp2)
          val getManualOffsets: Set[TopicPartition] => Task[Map[TopicPartition, Long]] =
            _ => ZIO.succeed(Map(tp1 -> 100L, tp2 -> 200L))

          val manual   = OffsetRetrieval.Manual(getManualOffsets, AutoOffsetStrategy.Earliest)
          val external = manual.toExternal

          for {
            externalOffsets <- external.getOffsets(tps)
          } yield assertTrue(
            external.defaultStrategy == AutoOffsetStrategy.Earliest,
            externalOffsets == Map(
              tp1 -> OffsetEpoch(100L, None),
              tp2 -> OffsetEpoch(200L, None)
            )
          )
        }
      ),
      test("make validates ConsumerSettings") {
        val settings = ConsumerSettings(List("host")).withProperty("enable.auto.commit", "true")
        val consumer = Consumer.make(settings).exit
        assertZIO(consumer)(failsWithA[IllegalArgumentException])
      },
      test("export metrics") {
        for {
          client   <- randomClient
          group    <- randomGroup
          consumer <- KafkaTestUtils.makeConsumer(client, Some(group))
          metrics  <- consumer.metrics
        } yield assert(metrics)(isNonEmpty)
      },
      suite("support manual seeking") {
        val manualOffsetSeek = 3L
        def manualSeekTest(
          defaultStrategy: AutoOffsetStrategy
        ): ZIO[Scope & Kafka, Throwable, Map[Int, Long]] = {
          val nrRecords      = 10
          val data           = (1 to nrRecords).map(i => s"key$i" -> s"msg$i")
          val partitionCount = 4
          for {
            topic   <- randomTopic
            group   <- randomGroup
            client1 <- randomClient
            client2 <- randomClient

            _        <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
            producer <- KafkaTestUtils.makeProducer
            produceToAll = ZIO.foreachDiscard(0 until partitionCount) { p =>
                             KafkaTestUtils.produceMany(producer, topic, p, data)
                           }
            _ <- produceToAll

            // Consume 5 records from partitions 0, 1 and 2 (not 3). This sets the current offset to 5.
            consumer1 <- KafkaTestUtils.makeConsumer(client1, Some(group))
            _ <- ZIO
                   .foreachDiscard(Chunk(0, 1, 2)) { partition =>
                     consumer1
                       .plainStream(Subscription.manual(topic, partition), Serde.string, Serde.string)
                       .take(5)
                       .transduce(ZSink.collectAllN[CommittableRecord[String, String]](5))
                       .mapConcatZIO { committableRecords =>
                         val records     = committableRecords.map(_.record)
                         val offsetBatch = OffsetBatch(committableRecords.map(_.offset))
                         offsetBatch.commit.as(records)
                       }
                       .runCollect
                   }
            // Start a new consumer with external offsets. The given offset per partition is:
            //  p0: 3, before the current offset => should consume from the given offset
            //  p1: _Maxvalue_, offset out of range (invalid) => should consume using default strategy
            //  p2: _nothing_ given => should consume from the committed offset
            //  p4: _nothing_ given => should consume using default strategy
            offsetRetrieval = OffsetRetrieval.External(
                                getOffsets = _ =>
                                  ZIO.attempt(
                                    Map(
                                      new TopicPartition(topic, 0) -> OffsetEpoch(manualOffsetSeek, None),
                                      new TopicPartition(topic, 1) -> OffsetEpoch(Long.MaxValue, None)
                                    )
                                  ),
                                defaultStrategy = defaultStrategy
                              )
            // Start the second consumer.
            consumer2 <- KafkaTestUtils.makeConsumer(
                           client2,
                           Some(group),
                           offsetRetrieval = offsetRetrieval
                         )
            c2Fib <- consumer2
                       .plainStream(Subscription.topics(topic), Serde.string, Serde.string)
                       .runFoldWhile(Map.empty[Int, Long])(_.size < partitionCount) { case (acc, record) =>
                         if (acc.contains(record.partition)) acc
                         else acc + (record.partition -> record.offset.offset)
                       }
                       .fork
            // For defaultStrategy 'latest' the second consumer won't see a record until we produce some more.
            produceFib <- produceToAll
                            .repeat(Schedule.spaced(1.second))
                            .when(defaultStrategy == AutoOffsetStrategy.Latest)
                            .fork
            c2Results <- c2Fib.join
            _         <- produceFib.interrupt
          } yield c2Results
        }

        Seq(
          test("manual seek with earliest default strategy") {
            for {
              consumeStartOffsets <- manualSeekTest(AutoOffsetStrategy.Earliest)
            } yield assertTrue(
              consumeStartOffsets(0) == manualOffsetSeek,
              consumeStartOffsets(1) == 0L,
              consumeStartOffsets(2) == 5L,
              consumeStartOffsets(3) == 0L
            )
          },
          test("manual seek with latest default strategy") {
            for {
              consumeStartOffsets <- manualSeekTest(AutoOffsetStrategy.Latest)
            } yield assertTrue(
              consumeStartOffsets(0) == manualOffsetSeek,
              consumeStartOffsets(1) >= 10L,
              consumeStartOffsets(2) == 5L,
              consumeStartOffsets(3) >= 10L
            )
          }
        )
      },
      suite("streamWithControl")(
        test(
          "it's possible to start a new consumption session from a Consumer that had a consumption session stopped previously"
        ) {
          val numberOfMessages: Int           = 100000
          val stopAfterMessages: Long         = 10L
          val kvs: Iterable[(String, String)] = Iterable.tabulate(numberOfMessages)(i => (s"key-$i", s"msg-$i"))

          def test(diagnostics: ConsumerDiagnostics): ZIO[Scope & Kafka, Throwable, TestResult] =
            for {
              clientId <- randomClient
              topic    <- randomTopic
              settings <- KafkaTestUtils.consumerSettings(clientId = clientId)
              consumer <- Consumer.make(settings.withDiagnostics(diagnostics))
              producer <- KafkaTestUtils.makeProducer
              _        <- KafkaTestUtils.produceMany(producer, topic, kvs)
              // Starting a consumption session to start the Runloop
              consumed0 <- ZIO.scoped {
                             for {
                               consumed          <- Ref.make(0L)
                               stopFirstStream   <- Promise.make[Nothing, Unit]
                               resumeFirstStream <- Promise.make[Nothing, Unit]
                               control <-
                                 consumer
                                   .plainStreamWithControl(
                                     Subscription.manual(topic -> 0),
                                     Serde.string,
                                     Serde.string
                                   )
                               // Pause after a small batch so `control.end` wins deterministically without a sleep.
                               fiber <- control.stream.tap { _ =>
                                          consumed.updateAndGet(_ + 1).flatMap { count =>
                                            if (count == stopAfterMessages)
                                              stopFirstStream.succeed(()) *> resumeFirstStream.await
                                            else ZIO.unit
                                          }
                                        }.runDrain.forkScoped
                               _         <- stopFirstStream.await
                               _         <- control.end
                               _         <- resumeFirstStream.succeed(())
                               _         <- fiber.join
                               consumed0 <- consumed.get
                               _         <- ZIO.logDebug(s"consumed0: $consumed0")
                             } yield consumed0
                           }

              _ <- ZIO.logDebug("About to sleep 5 seconds")
              _ <- ZIO.sleep(5.seconds)
              _ <- ZIO.logDebug("Slept 5 seconds")
              consumed1 <- consumer
                             .plainStream(Subscription.manual(topic -> 0), Serde.string, Serde.string)
                             .take(numberOfMessages.toLong)
                             .runCount
            } yield assert(consumed0)(isGreaterThan(0L) && isLessThan(numberOfMessages.toLong)) &&
              assert(consumed1)(equalTo(numberOfMessages.toLong))

          for {
            diagnostics <- SlidingDiagnostics.make[DiagnosticEvent](1000)
            testResult <- ZIO.scoped {
                            test(diagnostics)
                          }
            finalizationEvents <- diagnostics.queue.takeAll.map(_.filter(_.isFinalizationEvent))
          } yield testResult && assert(finalizationEvents)(
            // The order is very important.
            // The subscription must be finalized before the runloop, otherwise it creates a deadlock.
            equalTo(
              Chunk(
                SubscriptionFinalized,
                RunloopFinalized,
                ConsumerFinalized
              )
            )
          )
        }
      ),
      suite("does not process messages twice for transactional producer, even when rebalancing")({

        /**
         * Outline of this test:
         *   - A producer generates some messages on topic A,
         *   - a transactional consumer/producer pair (copier1) reads these and copies them to topic B transactionally,
         *   - after a few messages we start a second transactional consumer/producer pair (copier2) that does the same
         *     (in the same consumer group), this triggers a rebalance,
         *   - produce some more messages to topic A,
         *   - a consumer that empties topic B,
         *   - when enough messages have been received, the copiers are interrupted.
         *
         * We will assert that the produced messages to topic A correspond exactly with the read messages from topic B.
         */
        def testForPartitionAssignmentStrategy[T <: ConsumerPartitionAssignor: ClassTag] =
          test(implicitly[ClassTag[T]].runtimeClass.getName) {
            val partitionCount                                    = 6
            val messageCount                                      = 5000
            val allMessages                                       = (1 to messageCount).map(i => s"$i" -> f"msg$i%06d")
            val (messagesBeforeRebalance, messagesAfterRebalance) = allMessages.splitAt(messageCount / 2)

            def makeCopyingTransactionalConsumer(
              name: String,
              consumerGroupId: String,
              clientId: String,
              fromTopic: String,
              toTopic: String,
              consumerCreated: Promise[Throwable, Unit]
            ): ZIO[Kafka, Throwable, Unit] =
              ZIO.logAnnotate("consumer", name) {
                ZIO.scoped {
                  for {
                    consumer <- KafkaTestUtils.makeConsumer(
                                  clientId,
                                  Some(consumerGroupId),
                                  rebalanceSafeCommits = true,
                                  properties = Map(
                                    ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG ->
                                      implicitly[ClassTag[T]].runtimeClass.getName,
                                    ConsumerConfig.MAX_POLL_RECORDS_CONFIG -> "200"
                                  )
                                )
                    consumedMessagesCounter <- Ref.make(0)
                    _ <- consumedMessagesCounter.get
                           .flatMap(consumed => ZIO.logDebug(s"Consumed so far: $consumed"))
                           .repeat(Schedule.fixed(1.second))
                           .fork

                    transactionalId   <- randomThing("transactional")
                    tProducerSettings <- KafkaTestUtils.transactionalProducerSettings(transactionalId)
                    tProducer         <- TransactionalProducer.make(tProducerSettings, consumer)

                    tConsumer <-
                      consumer
                        .partitionedStream(Subscription.topics(fromTopic), Serde.string, Serde.string)
                        .flatMapPar(Int.MaxValue) { case (_, partitionStream) =>
                          ZStream.fromZIO(consumerCreated.succeed(())) *>
                            partitionStream.mapChunksZIO { records =>
                              ZIO.scoped {
                                for {
                                  t <- tProducer.createTransaction
                                  _ <- t.produceChunkBatch(
                                         records.map(r => new ProducerRecord(toTopic, r.key, r.value)),
                                         Serde.string,
                                         Serde.string,
                                         OffsetBatch(records.map(_.offset))
                                       )
                                  _ <- consumedMessagesCounter.update(_ + records.size)
                                } yield Chunk.empty
                              }
                            }
                        }
                        .runDrain
                  } yield tConsumer
                }
                  .tapError(e => ZIO.logError(s"Error: $e") *> consumerCreated.fail(e)) <* ZIO.logDebug("Done")
              }

            for {
              topicA <- randomTopic
              topicB <- randomTopic
              _      <- KafkaTestUtils.createCustomTopic(topicA, partitionCount)
              _      <- KafkaTestUtils.createCustomTopic(topicB, partitionCount)

              producer <- KafkaTestUtils.makeProducer
              _        <- KafkaTestUtils.produceMany(producer, topicA, messagesBeforeRebalance)

              copyingGroup <- randomGroup

              _ <- ZIO.logDebug("Starting copier 1")
              copier1ClientId = copyingGroup + "-1"
              copier1Created <- Promise.make[Throwable, Unit]
              copier1 <- makeCopyingTransactionalConsumer(
                           "1",
                           copyingGroup,
                           copier1ClientId,
                           topicA,
                           topicB,
                           copier1Created
                         ).fork
              _ <- copier1Created.await

              _ <- ZIO.logDebug("Starting copier 2")
              copier2ClientId = copyingGroup + "-2"
              copier2Created <- Promise.make[Throwable, Unit]
              copier2 <- makeCopyingTransactionalConsumer(
                           "2",
                           copyingGroup,
                           copier2ClientId,
                           topicA,
                           topicB,
                           copier2Created
                         ).fork
              _ <- ZIO.logDebug("Waiting for copier 2 to start")
              _ <- copier2Created.await

              _ <- ZIO.logDebug("Producing some more messages")
              _ <- KafkaTestUtils.produceMany(producer, topicA, messagesAfterRebalance)

              _                 <- ZIO.logDebug("Collecting messages on topic B")
              groupB            <- randomGroup
              validatorClientId <- randomClient
              consumer <- KafkaTestUtils.makeTransactionalConsumer(
                            validatorClientId,
                            groupB,
                            properties = Map(ConsumerConfig.MAX_POLL_RECORDS_CONFIG -> "200")
                          )
              messagesOnTopicB <- ZIO.logAnnotate("consumer", "validator") {
                                    consumer
                                      .plainStream(Subscription.topics(topicB), Serde.string, Serde.string)
                                      .mapChunksZIO(chunk => ZIO.logDebug(s"Received ${chunk.size} records").as(chunk))
                                      .mapChunks(_.map(_.value))
                                      .take(messageCount.toLong)
                                      .timeout(10.seconds)
                                      .runCollect
                                      .tapError(e => ZIO.logError(s"Error: $e")) <* ZIO.logDebug("Done")
                                  }
              _ <- copier1.interrupt
              _ <- copier2.interrupt
              messagesOnTopicBCount         = messagesOnTopicB.size
              messagesOnTopicBDistinctCount = messagesOnTopicB.distinct.size
            } yield assertTrue(messageCount == messagesOnTopicBCount && messageCount == messagesOnTopicBDistinctCount)
          }

        // Test for all default partition assignment strategies except the not supported CooperativeStickyAssignor:
        Seq(
          testForPartitionAssignmentStrategy[RangeAssignor],
          testForPartitionAssignmentStrategy[RoundRobinAssignor],
          testForPartitionAssignmentStrategy[StickyAssignor]
          // Not supported: testForPartitionAssignmentStrategy[CooperativeStickyAssignor]
        )
      }: _*) @@ nonFlaky(2),
      suite("rebalanceSafeCommits prevents processing messages twice when rebalancing - classic group protocol") {

        /**
         * Outline of this test:
         *   - A producer generates some messages on every partition of a topic (2 partitions),
         *   - A consumer starts reading from the topic. It is the only consumer so it handles all partitions.
         *   - After a few messages a second consumer is started. One partition will be re-assigned.
         *
         * Since the first consumer is slow, we expect it to not have committed the offsets yet when the rebalance
         * happens. As a consequence, the second consumer would see some messages the first consumer already consumed.
         *
         * '''However,''' since we enable `rebalanceSafeCommits` on the first consumer, no messages should be consumed
         * by both consumers.
         */
        def testForPartitionAssignmentStrategy[T <: ConsumerPartitionAssignor: ClassTag] =
          test(implicitly[ClassTag[T]].runtimeClass.getName) {
            val partitionCount = 2

            def makeConsumer(
              clientId: String,
              groupId: String,
              rebalanceSafeCommits: Boolean
            ): ZIO[Scope with Kafka, Throwable, Consumer] =
              for {
                settings <- KafkaTestUtils.consumerSettings(
                              clientId = clientId,
                              groupId = Some(groupId),
                              `max.poll.records` = 1,
                              rebalanceSafeCommits = rebalanceSafeCommits,
                              maxRebalanceDuration = 60.seconds,
                              groupProtocol = ClassicGroupProtocol
                            )
                consumer <- Consumer.make(settings)
              } yield consumer

            for {
              topic <- randomTopic
              subscription = Subscription.topics(topic)
              clientId1 <- randomClient
              clientId2 <- randomClient
              groupId   <- randomGroup
              _         <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
              // Produce one message to all partitions, every 500 ms
              producer <- KafkaTestUtils.makeProducer
              pFib <- ZStream
                        .fromSchedule(Schedule.fixed(500.millis))
                        .mapZIO { i =>
                          ZIO.foreachDiscard(0 until partitionCount) { p =>
                            KafkaTestUtils.produceMany(producer, topic, p, Seq((s"key-$p-$i", s"msg-$p-$i")))
                          }
                        }
                        .runDrain
                        .fork
              _              <- ZIO.logDebug("Starting consumer 1")
              c1             <- makeConsumer(clientId1, groupId, rebalanceSafeCommits = true)
              c1Sleep        <- Ref.make[Int](3)
              c1Started      <- Promise.make[Nothing, Unit]
              c1Keys         <- Ref.make(Chunk.empty[String])
              stream1Control <- c1.plainStreamWithControl(subscription, Serde.string, Serde.string)

              fib1 <-
                ZIO
                  .logAnnotate("consumer", "1") {
                    // When the stream ends, the topic subscription ends as well. Because of that the consumer
                    // shuts down and commits are no longer possible. Therefore, we signal the second consumer in
                    // such a way that it doesn't close the stream.
                    stream1Control.stream
                      .tap(record =>
                        ZIO.logDebug(
                          s"Received record with offset ${record.partition}:${record.offset.offset} and key ${record.key}"
                        )
                      )
                      .tap { record =>
                        // Signal consumer 2 can start when a record is seen for every partition.
                        for {
                          keys <- c1Keys.updateAndGet(_ :+ record.key)
                          _    <- c1Started.succeed(()).when(keys.map(_.split('-')(1)).toSet.size == partitionCount)
                        } yield ()
                      }
                      // Buffer so that the above can run ahead of the below, this is important;
                      // we want consumer 2 to start before consumer 1 commits.
                      .buffer(partitionCount)
                      .mapZIO { record =>
                        for {
                          s <- c1Sleep.get
                          _ <- ZIO.sleep(s.seconds)
                          _ <-
                            ZIO.logDebug(
                              s"Committing offset ${record.partition}:${record.offset.offset} for key ${record.key}"
                            )
                          _ <- record.offset.commit
                        } yield record.key
                      }
                      .runCollect
                      .map(_.toSet)
                  }
                  .fork
              _  <- c1Started.await
              _  <- ZIO.logDebug("Starting consumer 2")
              c2 <- makeConsumer(clientId2, groupId, rebalanceSafeCommits = false)
              fib2 <- ZIO
                        .logAnnotate("consumer", "2") {
                          c2
                            .plainStream(subscription, Serde.string, Serde.string)
                            .tap(msg => ZIO.logDebug(s"Received ${msg.key}"))
                            .mapZIO(msg => msg.offset.commit.as(msg.key))
                            .take(5)
                            .runCollect
                            .map(_.toSet)
                        }
                        .fork
              _                   <- ZIO.logDebug("Waiting for consumers to end")
              c2Keys: Set[String] <- fib2.join
              _                   <- ZIO.logDebug("Consumer 2 ready")
              _                   <- c1Sleep.set(0)
              _                   <- stream1Control.end
              _                   <- fib1.join
              c1Keys              <- c1Keys.get
              _                   <- ZIO.logDebug("Consumer 1 ready")
              _                   <- pFib.interrupt
            } yield assertTrue((c1Keys.toSet intersect c2Keys).isEmpty)
          }

        // Test for both default partition assignment strategies
        Seq(
          testForPartitionAssignmentStrategy[RangeAssignor],
          testForPartitionAssignmentStrategy[CooperativeStickyAssignor]
        )
      },
      test("rebalanceSafeCommits prevents processing messages twice when rebalancing - consumer group protocol") {

        /**
         * Outline of this test:
         *   - A producer generates some messages on every partition of a topic (2 partitions),
         *   - A consumer starts reading from the topic. It is the only consumer so it handles all partitions.
         *   - After a few messages a second consumer is started. One partition will be re-assigned.
         *
         * Since the first consumer is slow, we expect it to not have committed the offsets yet when the rebalance
         * happens. As a consequence, the second consumer would see some messages the first consumer already consumed.
         *
         * '''However,''' since we enable `rebalanceSafeCommits` on the first consumer, no messages should be consumed
         * by both consumers.
         */
        val partitionCount = 2

        def makeConsumer(
          clientId: String,
          groupId: String,
          rebalanceSafeCommits: Boolean
        ): ZIO[Scope with Kafka, Throwable, Consumer] =
          for {
            settings <- KafkaTestUtils.consumerSettings(
                          clientId = clientId,
                          groupId = Some(groupId),
                          `max.poll.records` = 1,
                          rebalanceSafeCommits = rebalanceSafeCommits,
                          maxRebalanceDuration = 60.seconds,
                          groupProtocol = ConsumerGroupProtocol
                        )
            consumer <- Consumer.make(settings)
          } yield consumer

        for {
          topic <- randomTopic
          subscription = Subscription.topics(topic)
          clientId1 <- randomClient
          clientId2 <- randomClient
          groupId   <- randomGroup
          _         <- KafkaTestUtils.createCustomTopic(topic, partitionCount)
          // Produce one message to all partitions, every 500 ms
          producer <- KafkaTestUtils.makeProducer
          pFib <- ZStream
                    .fromSchedule(Schedule.fixed(500.millis))
                    .mapZIO { i =>
                      ZIO.foreachDiscard(0 until partitionCount) { p =>
                        KafkaTestUtils.produceMany(producer, topic, p, Seq((s"key-$p-$i", s"msg-$p-$i")))
                      }
                    }
                    .runDrain
                    .fork
          _              <- ZIO.logDebug("Starting consumer 1")
          c1             <- makeConsumer(clientId1, groupId, rebalanceSafeCommits = true)
          c1Sleep        <- Ref.make[Int](3)
          c1Started      <- Promise.make[Nothing, Unit]
          c1Keys         <- Ref.make(Chunk.empty[String])
          stream1Control <- c1.plainStreamWithControl(subscription, Serde.string, Serde.string)

          fib1 <-
            ZIO
              .logAnnotate("consumer", "1") {
                // When the stream ends, the topic subscription ends as well. Because of that the consumer
                // shuts down and commits are no longer possible. Therefore, we signal the second consumer in
                // such a way that it doesn't close the stream.
                stream1Control.stream
                  .tap(record =>
                    ZIO.logDebug(
                      s"Received record with offset ${record.partition}:${record.offset.offset} and key ${record.key}"
                    )
                  )
                  .tap { record =>
                    // Signal consumer 2 can start when a record is seen for every partition.
                    for {
                      keys <- c1Keys.updateAndGet(_ :+ record.key)
                      _    <- c1Started.succeed(()).when(keys.map(_.split('-')(1)).toSet.size == partitionCount)
                    } yield ()
                  }
                  // Buffer so that the above can run ahead of the below, this is important;
                  // we want consumer 2 to start before consumer 1 commits.
                  .buffer(partitionCount)
                  .mapZIO { record =>
                    for {
                      s <- c1Sleep.get
                      _ <- ZIO.sleep(s.seconds)
                      _ <-
                        ZIO.logDebug(
                          s"Committing offset ${record.partition}:${record.offset.offset} for key ${record.key}"
                        )
                      _ <- record.offset.commit
                    } yield record.key
                  }
                  .runCollect
                  .map(_.toSet)
              }
              .fork
          _  <- c1Started.await
          _  <- ZIO.logDebug("Starting consumer 2")
          c2 <- makeConsumer(clientId2, groupId, rebalanceSafeCommits = false)
          fib2 <- ZIO
                    .logAnnotate("consumer", "2") {
                      c2
                        .plainStream(subscription, Serde.string, Serde.string)
                        .tap(msg => ZIO.logDebug(s"Received ${msg.key}"))
                        .mapZIO(msg => msg.offset.commit.as(msg.key))
                        .take(5)
                        .runCollect
                        .map(_.toSet)
                    }
                    .fork
          _                   <- ZIO.logDebug("Waiting for consumers to end")
          c2Keys: Set[String] <- fib2.join
          _                   <- ZIO.logDebug("Consumer 2 ready")
          _                   <- c1Sleep.set(0)
          _                   <- stream1Control.end
          _                   <- fib1.join
          c1Keys              <- c1Keys.get
          _                   <- ZIO.logDebug("Consumer 1 ready")
          _                   <- pFib.interrupt
        } yield assertTrue((c1Keys.toSet intersect c2Keys).isEmpty)
      }
    )

  // Tests that are sensitive to having multiple tests on the same shared kafka broker
  private val sensitiveSuite =
    suite("sensitive suite")(
      Seq(ClassicGroupProtocol, ConsumerGroupProtocol).map { groupProtocol =>
        test("a consumer timeout interrupts the stream and shuts down the consumer") {
          ZIO.scoped {
            // Setup of this test:
            // - Set the max stream pull interval very low: a couple of seconds.
            // - Continuously produce records so that data is always available.
            // - Consumer 1 consumes very slowly; each chunk takes more than the max poll interval.
            // - Consumer 2 is fast.
            // - We assert that consumer 1 is interrupted and that consumer 2 is stopped.
            //
            // Note: the ConsumerGroupProtocol needs a longer delay because rebalances take longer. On a very busy
            // machine, the runloop might be delayed enough that the consumer continues consuming.
            val consumerDelay = groupProtocol match {
              case ClassicGroupProtocol  => 10.seconds
              case ConsumerGroupProtocol => 20.seconds
            }
            for {
              topic1   <- randomTopic
              topic2   <- randomTopic
              group    <- randomGroup
              clientId <- randomClient
              _        <- KafkaTestUtils.createCustomTopic(topic1)
              _        <- KafkaTestUtils.createCustomTopic(topic2)

              producerSchedule = Schedule.fixed(500.millis).jittered
              producer <- KafkaTestUtils.makeProducer
              _        <- KafkaTestUtils.scheduledProduce(producer, topic1, producerSchedule).runDrain.forkScoped
              _        <- KafkaTestUtils.scheduledProduce(producer, topic2, producerSchedule).runDrain.forkScoped

              settings <- KafkaTestUtils
                            .consumerSettings(
                              clientId = clientId,
                              groupId = Some(group),
                              `max.poll.records` = 2,
                              groupProtocol = groupProtocol
                            )
                            .map {
                              _.withoutPartitionPreFetching
                                .withPollTimeout(100.millis)
                                .withMaxStreamPullInterval(2.seconds)
                            }
              consumer <- Consumer.make(settings)
              // The slow consumer:
              c1 <-
                consumer
                  .plainStream(Subscription.topics(topic1), Serde.string, Serde.string)
                  // Consumer timeout detection is done per chunk. From here on, work per chunk
                  .chunks
                  // Sleep for some seconds to simulate a consumer that is stuck (only sleep for the first chunk).
                  // Because slow consumers are only detected once every run-loop, detection can take many seconds.
                  .tap { c =>
                    (ZIO.logDebug("Sleeping for 10 seconds") *> sleepInterruptible(consumerDelay))
                      .when(c.head.key == "key0")
                  }
                  // Use `take` to ensure the test ends quickly, even when the interrupt fails to occur.
                  .take(8)
                  .runDrain
                  .exit
                  .fork
              // Another consumer:
              _ <- consumer
                     .plainStream(Subscription.topics(topic2), Serde.string, Serde.string)
                     .runDrain
                     .forkScoped
              c1Exit        <- c1.join
              subscriptions <- consumer.subscription
            } yield assertTrue(
              c1Exit.isFailure,
              subscriptions.isEmpty
            )
          }
        } @@ nonFlaky(3)
      }
    ) @@ sequential

  override def spec: Spec[TestEnvironment with Scope, Throwable] =
    suite("ConsumerSpec")(
      commonSuite(ClassicGroupProtocol).provideSomeShared[Scope](Kafka.embedded),
      commonSuite(ConsumerGroupProtocol).provideSomeShared[Scope](Kafka.embedded),
      otherSuite.provideSomeShared[Scope](Kafka.embedded),
      sensitiveSuite.provideSomeShared[Scope](Kafka.embedded)
    ) @@ withLiveClock @@ timeout(2.minutes) @@ timed @@ parallelN(4)

  private final implicit class ConsumerDiagnosticsOps(private val event: DiagnosticEvent) extends AnyVal {
    def isFinalizationEvent: Boolean = event match {
      case SubscriptionFinalized => true
      case RunloopFinalized      => true
      case ConsumerFinalized     => true
      case _                     => false
    }
  }

  private def sleepInterruptible(delay: Duration): UIO[Unit] = {
    val sleepDuration = 100.millis
    val delayCount    = delay.dividedBy(sleepDuration).toInt
    ZIO.sleep(sleepDuration).repeatN(delayCount)
  }

}
