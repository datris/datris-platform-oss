package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.ledger.{AccessLedger, LedgerFixtures, LedgerReadFake}
import ai.datris.testsupport.GlobalStateFixture
import com.google.gson.JsonParser
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.client.MongoCollection
import org.bson.Document
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.http.ResponseEntity

import java.lang.reflect.{InvocationHandler, Method, Proxy}

/** plans/stories/access-ledger-api-mcp-ui.md, "Things to get right": every
  * ledger read carries maxTimeMS, and a read that runs out of time answers
  * 503 asking for a narrower filter, not 500. Also the export with the
  * ledger off. */
class AccessLedgerAPITimeoutSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    /** A collection on which every call fails as a server-side maxTimeMS expiry. */
    private def timingOut: MongoCollection[Document] =
        Proxy
            .newProxyInstance(
                getClass.getClassLoader,
                Array(classOf[MongoCollection[_]]),
                new InvocationHandler {
                    override def invoke(proxy: Any, m: Method, args: Array[AnyRef]): AnyRef =
                        if (m.getName == "toString") "timing-out collection"
                        else throw new MongoExecutionTimeoutException(50, "operation exceeded time limit")
                }
            )
            .asInstanceOf[MongoCollection[Document]]

    override def beforeEach(): Unit = {
        GlobalStateFixture.installEnv(LedgerFixtures.env(on = true))
        AccessLedger.collectionOverride = (_: String) => timingOut
        AccessLedger.active = true
    }

    private def controller = new AccessLedgerAPIController

    private def call(name: String, params: (String, String)*): ResponseEntity[String] =
        LedgerReadFake.invoke(controller, name, params.toMap).asInstanceOf[ResponseEntity[String]]

    test("a page or facets read that runs out of time is 503 naming a narrower filter") {
        Seq(call("list", "dataset" -> "orders"), call("facets")).foreach { res =>
            assert(res.getStatusCode.value == 503, res.getStatusCode + " " + res.getBody)
            val err = JsonParser.parseString(res.getBody).getAsJsonObject.get("error").getAsString
            assert(err.contains("took too long") && err.contains("since"), err)
        }
    }

    test("the export with the ledger off is a JSON answer naming USE_ACCESS_LEDGER, not a CSV") {
        AccessLedger.active = false
        val (req, _) = ai.datris.auth.ScopeDenialFixtures.request(null, "GET", "/api/v1/access-ledger/export")
        val resp = new ai.datris.config.ReplayScopeFixtures.Resp
        LedgerReadFake.invoke(controller, "export", Map.empty, req, resp.response)
        assert(resp.status == 404, resp.status + " " + resp.body)
        val o = JsonParser.parseString(resp.body).getAsJsonObject
        assert(!o.get("enabled").getAsBoolean)
        assert(o.get("message").getAsString.contains("USE_ACCESS_LEDGER"))
    }
}
