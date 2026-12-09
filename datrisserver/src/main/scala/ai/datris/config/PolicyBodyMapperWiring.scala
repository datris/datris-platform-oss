package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.policy.PolicyTargets
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationListener
import org.springframework.context.event.ContextRefreshedEvent
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.AbstractJackson2HttpMessageConverter
import org.springframework.stereotype.Component
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter

import scala.collection.JavaConverters._

/** Gives the agent policy gate the very Jackson mapper the handlers'
  * `@RequestBody` JSON is bound with ([[PolicyTargets.bodyMapper]]), so the
  * gate reads a body's target field exactly as the handler will
  * (plans/stories/pipeline-delete-policy-override-applies.md). */
@Component
class PolicyBodyMapperWiring extends ApplicationListener[ContextRefreshedEvent] {
    override def onApplicationEvent(event: ContextRefreshedEvent): Unit =
        PolicyBodyMapperWiring.wire(event.getApplicationContext.getBeansOfType(classOf[RequestMappingHandlerAdapter]).values().asScala.toSeq)
}

object PolicyBodyMapperWiring {

    private val logger = LoggerFactory.getLogger(getClass)

    /** The mapper of the converter the dispatcher picks for a JSON body (the
      * first that reads `application/json` into a `Map`), when it is a Jackson
      * converter with no per-type mapper for `Map`; None when it is anything
      * else, which the gate cannot mirror. */
    def jsonMapper(converters: Seq[HttpMessageConverter[_]]): Option[ObjectMapper] =
        converters.find(_.canRead(classOf[java.util.Map[_, _]], MediaType.APPLICATION_JSON)).flatMap {
            case j: AbstractJackson2HttpMessageConverter =>
                val perType = Option(j.getObjectMappersForType(classOf[java.util.Map[_, _]])).exists(!_.isEmpty)
                if (perType) None else Option(j.getObjectMapper)
            case _ => None
        }

    /** Installs the handlers' JSON mapper, or, when it cannot be mirrored,
      * none: every body target is then unreadable (the strictest rule). */
    def wire(adapters: Seq[RequestMappingHandlerAdapter]): Unit = {
        val converters = adapters.flatMap(a => Option(a.getMessageConverters).map(_.asScala.toSeq).getOrElse(Nil))
        if (converters.isEmpty) return
        jsonMapper(converters) match {
            case Some(m) => PolicyTargets.bodyMapper = m
            case None =>
                logger.warn("agent policy: the JSON body converter is not a Jackson converter the gate can mirror; body-named targets are judged as unreadable")
                PolicyTargets.bodyMapper = null
        }
    }
}
