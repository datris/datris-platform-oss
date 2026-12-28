package ai.datris.util

import org.apache.kafka.clients.producer.{KafkaProducer, ProducerConfig}
import org.scalatest.funsuite.AnyFunSuite

/** The Kafka destination's producer settings must be accepted by the
  * kafka-clients version on the classpath. Constructing a producer validates
  * them and needs no broker (nothing connects until the first send). */
class KafkaLoaderProducerPropsSpec extends AnyFunSuite {

    private def construct(timeoutMs: Int, user: String = null, pass: String = null): Unit = {
        val props = KafkaLoader.producerProps("localhost:1", timeoutMs, user, pass)
        new KafkaProducer[String, String](props).close(java.time.Duration.ZERO)
    }

    test("a producer starts with the default timeout, an explicit one, and a non-positive one") {
        construct(10000)
        construct(2500)
        construct(0)
        construct(-1)
    }

    test("a producer starts with SASL/PLAIN credentials") {
        construct(10000, "user", "secret")
    }

    test("linger is pinned to 0 and the three timeouts share one value") {
        val props = KafkaLoader.producerProps("localhost:1", 2500, null, null)
        assert(props.get(ProducerConfig.LINGER_MS_CONFIG) == "0")
        assert(props.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG) == "2500")
        assert(props.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG) == "2500")
        assert(props.get(ProducerConfig.MAX_BLOCK_MS_CONFIG) == "2500")
        assert(!props.containsKey("sasl.jaas.config"))
    }
}
