package zio.kafka.consumer

import org.apache.kafka.clients.consumer.{ GroupProtocol => JGroupProtocol }

sealed trait GroupProtocol {
  val name: String
}

/** The Classic consumer group protocol (pre KIP-848). */
case object ClassicGroupProtocol extends GroupProtocol {
  val name: String = JGroupProtocol.CLASSIC.name
}

/** The Consumer rebalance protocol (KIP-848). */
case object ConsumerGroupProtocol extends GroupProtocol {
  val name: String = JGroupProtocol.CONSUMER.name
}
