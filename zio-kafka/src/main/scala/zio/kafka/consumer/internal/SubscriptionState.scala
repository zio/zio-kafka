package zio.kafka.consumer.internal

import zio.{ NonEmptyChunk, Promise }
import zio.kafka.consumer.{ InvalidSubscriptionUnion, Subscription }

private[internal] sealed trait SubscriptionState {
  def isSubscribed: Boolean
  def subscriptionInfos: Set[SubscriptionInfo]
  def addSubscription(
    newSubscription: Subscription,
    ended: Promise[Throwable, Unit]
  ): Either[InvalidSubscriptionUnion, SubscriptionState]
  def removeSubscription(removeSubscription: Subscription): SubscriptionState
}

private[internal] object SubscriptionState {

  /**
   * The consumer is not subscribed.
   */
  case object NotSubscribed extends SubscriptionState {
    def isSubscribed: Boolean                    = false
    def subscriptionInfos: Set[SubscriptionInfo] = Set.empty

    override def addSubscription(
      newSubscription: Subscription,
      ended: Promise[Throwable, Unit]
    ): Either[InvalidSubscriptionUnion, SubscriptionState] = {
      val newSubscriptionInfo = SubscriptionInfo(newSubscription, ended)
      Right(SubscriptionState.Subscribed(Set(newSubscriptionInfo), newSubscription))
    }

    override def removeSubscription(removeSubscription: Subscription): SubscriptionState = this
  }

  /**
   * The consumer is subscribed to some topics.
   *
   * @param subscriptionInfos
   *   a non-empty set of subscriptions as requested by the user
   * @param union
   *   the union of the subscriptions as calculated by [[zio.kafka.consumer.Subscription.unionAll]]
   */
  final case class Subscribed(subscriptionInfos: Set[SubscriptionInfo], union: Subscription) extends SubscriptionState {
    def isSubscribed: Boolean = true

    override def addSubscription(
      newSubscription: Subscription,
      ended: Promise[Throwable, Unit]
    ): Either[InvalidSubscriptionUnion, SubscriptionState] = {
      val newSubscriptionInfo = SubscriptionInfo(newSubscription, ended)
      val subs =
        NonEmptyChunk.fromIterable(newSubscription, this.subscriptionInfos.map(_.subscription))

      Subscription.unionAll(subs) match {
        case None        => Left(InvalidSubscriptionUnion(subs))
        case Some(union) => Right(SubscriptionState.Subscribed(this.subscriptionInfos + newSubscriptionInfo, union))
      }
    }

    override def removeSubscription(removeSubscription: Subscription): SubscriptionState = {
      val newUnion: Option[(Subscription, NonEmptyChunk[SubscriptionInfo])] =
        NonEmptyChunk
          .fromIterableOption(this.subscriptionInfos.filter(_.subscription != removeSubscription))
          .flatMap(subs => Subscription.unionAll(subs.map(_.subscription)).map(_ -> subs))

      newUnion match {
        case None                            => SubscriptionState.NotSubscribed
        case Some((union, newSubscriptions)) => SubscriptionState.Subscribed(newSubscriptions.toSet, union)
      }
    }
  }
}

/**
 * @param subscription
 *   the user's subscription
 * @param ended
 *   a promise which, when completed, interrupts the stream of partition assignments (the 'outer' stream)
 */
private[internal] final case class SubscriptionInfo(
  subscription: Subscription,
  ended: Promise[Throwable, Unit]
)
