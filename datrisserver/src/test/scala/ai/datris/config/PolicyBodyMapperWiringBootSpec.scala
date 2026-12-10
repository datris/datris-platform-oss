package ai.datris.config

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.policy.PolicyTargets
import ai.datris.testsupport.GlobalStateFixture
import com.fasterxml.jackson.databind.ObjectMapper
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration
import org.springframework.boot.servlet.autoconfigure.HttpEncodingAutoConfiguration
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext
import org.springframework.boot.webmvc.autoconfigure.{DispatcherServletAutoConfiguration, WebMvcAutoConfiguration}
import org.springframework.context.annotation.{Configuration, Import}
import org.springframework.core.env.MapPropertySource
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.web.filter.CharacterEncodingFilter
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter

import scala.collection.JavaConverters._

/** PolicyBodyMapperWiring through a real ContextRefreshedEvent, with Spring
  * Boot's auto-configured MVC, message converters and Jackson 2 mapper (not
  * the whole application): the gate reads bodies with the mapper the JSON
  * converter binds them with, and Boot's encoding filter forces UTF-8 on the
  * request, so a body with no declared charset is decoded as UTF-8. */
class PolicyBodyMapperWiringBootSpec extends AnyFunSuite with GlobalStateFixture {

    test("on context refresh the gate gets the mapper of Boot's JSON converter, which is Boot's Jackson 2 ObjectMapper") {
        val ctx = new AnnotationConfigServletWebServerApplicationContext()
        ctx.getEnvironment.getPropertySources.addFirst(
            new MapPropertySource("wiring-spec", Map[String, AnyRef]("server.port" -> "0", "server.address" -> "127.0.0.1").asJava)
        )
        ctx.register(classOf[PolicyBodyMapperWiringBootConfig])
        val saved = PolicyTargets.bodyMapper
        PolicyTargets.bodyMapper = null
        try {
            ctx.refresh()
            val adapter = ctx.getBean(classOf[RequestMappingHandlerAdapter])
            val conv = adapter.getMessageConverters.asScala.collectFirst { case j: MappingJackson2HttpMessageConverter => j }
                .getOrElse(fail("Boot registered no Jackson 2 JSON converter: " + adapter.getMessageConverters))
            assert(PolicyTargets.bodyMapper != null, "the listener did not wire the mapper")
            assert(PolicyTargets.bodyMapper eq conv.getObjectMapper)
            assert(PolicyTargets.bodyMapper eq ctx.getBean(classOf[ObjectMapper]))
            val encoding = ctx.getBean(classOf[CharacterEncodingFilter])
            assert(encoding.getEncoding == "UTF-8" && encoding.isForceRequestEncoding)
        } finally {
            ctx.close()
            PolicyTargets.bodyMapper = saved
        }
    }
}

@Configuration
@ImportAutoConfiguration(
    Array(
        classOf[TomcatServletWebServerAutoConfiguration],
        classOf[DispatcherServletAutoConfiguration],
        classOf[WebMvcAutoConfiguration],
        classOf[HttpMessageConvertersAutoConfiguration],
        classOf[Jackson2AutoConfiguration],
        classOf[HttpEncodingAutoConfiguration]
    )
)
@Import(Array(classOf[PolicyBodyMapperWiring]))
class PolicyBodyMapperWiringBootConfig
