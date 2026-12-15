package ai.datris.api

/*
Datris
Copyright (C) 2026 Datris (https://datris.ai)
 */

import ai.datris.audit.{AuditClassifier, AuditEntry, AuditLog}
import ai.datris.auth.{CallerVisibility, CapabilityRoutes, CapabilityScopes, InstallWideDenial, MCPToolRoutes, RouteCheck, ScopeDenialFixtures}
import ai.datris.config.{CapabilityInterceptor, RequiresRole, RoleEnforcementInterceptor, TenantInterceptor}
import ai.datris.config.ReplayScopeFixtures.Resp
import ai.datris.incident.RecoveryKey
import ai.datris.ledger.{AccessLedger, AccessLedgerRoutes, AccessRecord, LedgerFixtures, LedgerReadFake}
import ai.datris.model.{Capability, DatrisEnvironment, ResolvedKey, User, UserContext}
import ai.datris.policy.PolicyRoutes
import ai.datris.testsupport.GlobalStateFixture
import ai.datris.util.APIKeyValidator
import ai.datris.util.InMemoryUserDb.grants
import com.google.gson.{JsonObject, JsonParser}
import jakarta.servlet.http.HttpServletResponse
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.{doAnswer, mock, when}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.{GetMapping, RequestMapping}
import org.springframework.web.method.HandlerMethod

import java.io.{PrintWriter, StringWriter}
import java.time.Instant
import scala.collection.JavaConverters._
import scala.collection.mutable

/** Story: Data access ledger 4 (plans/stories/access-ledger-api-mcp-ui.md),
  * Acceptance `AccessLedgerAccessSpec`, Decisions 1, 3, 4, 6 and 9, the owner
  * rulings of 2026-12-14 (readers are admins and keys holding
  * `access-ledger:read`; limited callers get the install-wide 403; the CSV
  * neutralises spreadsheet formulas) and the adversarial cases asked for.
  *
  * Gates are driven through the real `CapabilityInterceptor.preHandle` and
  * `RoleEnforcementInterceptor.preHandle` (no handler runs); the controller
  * through its own methods over [[LedgerReadFake]] (seam: the existing
  * `AccessLedger.collectionOverride`), with `@RequestParam`s bound by name.
  *
  * Assumed (names from the story's Files and Decisions):
  * {{{
  * // ai.datris.api
  * @RestController @RequestMapping(Array("/api/v1/access-ledger")) @RequiresRole(Array("admin"))
  * class AccessLedgerAPIController {
  *   @GetMapping def list(since, until, actor, actorType, keyOwner, keyTeam, dataset, pipeline,
  *                        resolution, flagged, accessType, outcome, limit, cursor): ResponseEntity[String]
  *     // 200 {"enabled": true, "entries": [toPublicJson...], "nextCursor"?}; ledger off: 200 {"enabled": false, "entries": []}
  *     // a bad since/until (not ISO-8601 or epoch millis): 400
  *   @GetMapping("/facets") def facets(): ResponseEntity[String]      // ledger off: 200 {"enabled": false, ...}
  *   @GetMapping("/status") def status(): ResponseEntity[String]      // {"enabled": Boolean, ...}
  *   @GetMapping("/export") def export(the list filters but limit and cursor, request, response): Unit
  *     // text/csv, header CsvColumns below, one row per dataset, newest first, at most 50,000 rows;
  *     // AuditLog.record(request, "access-ledger", "export", ...) once
  * }
  * // auth: CapabilityScopes.Vocabulary gains "access-ledger" -> Seq("read");
  * //       CapabilityRoutes.routes gains GET /api/v1/access-ledger and GET /api/v1/access-ledger/(any tail) -> access-ledger:read;
  * //       CapabilityRoutes.InstallWideForLimited gains both patterns.
  * }}}
  * Parameter types are free (String, Integer, Boolean): the calls bind them
  * as Spring does. */
class AccessLedgerAccessSpec extends AnyFunSuite with BeforeAndAfterEach with GlobalStateFixture {

    import LedgerReadFake._

    private var store: LedgerReadFake = _
    private val audit = mutable.ArrayBuffer[AuditEntry]()
    private val ledgerWritten = mutable.ArrayBuffer[AccessRecord]()

    private val Base = "/api/v1/access-ledger"
    private val Paths = Seq(Base, Base + "/status", Base + "/facets", Base + "/export")

    private def envOn(ledger: Boolean = true): DatrisEnvironment =
        ScopeDenialFixtures
            .auditEnv(logReads = false)
            .copy(useUserAuth = true, useAccessLedger = ledger, accessLedgerTableName = LedgerFixtures.Table)

    override def beforeEach(): Unit = {
        UserContext.clear()
        audit.clear()
        ledgerWritten.clear()
        AuditLog.sinkOverride = (e: AuditEntry) => { audit.synchronized(audit += e); () }
        GlobalStateFixture.installEnv(envOn())
        store = new LedgerReadFake
        AccessLedger.collectionOverride = (_: String) => store.collection
        AccessLedger.active = true
        AccessLedger.sinkOverride = (r: AccessRecord) => { ledgerWritten.synchronized(ledgerWritten += r); () }
        assume(
            !sys.env.get("CAPABILITY_ENFORCEMENT").exists(_.equalsIgnoreCase("log-only")),
            "CAPABILITY_ENFORCEMENT=log-only is set in this environment"
        )
        assume(sys.env.get(CapabilityScopes.InertScopesEnv).isEmpty, CapabilityScopes.InertScopesEnv + " is set in this environment")
    }

    override def afterEach(): Unit = {
        UserContext.clear()
        APIKeyValidator.invalidateCache()
    }

    // ------------------------------------------------------------ callers (invented names only)

    private def stored(label: String, raw: String*): ResolvedKey = {
        val (kept, inert) = CapabilityScopes.partition(Capability.parseList(raw))
        ResolvedKey(None, label, kept, isLegacyFullAccess = false, inertCapabilities = inert)
    }

    private val rheaUser = User("rhea", "h", User.RoleAdmin, null, null, null)
    private val edUser = User("ed", "h", User.RoleEditor, null, null, null)
    private val vicUser = User("vic", "h", User.RoleViewer, null, null, null)
    private val bobUser = User("bob", "h", User.RoleEditor, null, null, null, restricted = true, catalogGrants = grants("Sales" -> "edit"))

    private def session(u: User): ResolvedKey = APIKeyValidator.resolveFromSession(u)

    private val legacyKey = ResolvedKey(None, "legacy-agent", Seq(Capability.FullAccess), isLegacyFullAccess = true)
    private val uiKey = ResolvedKey(None, "ui", Seq(Capability.FullAccess), isLegacyFullAccess = true)

    /** Scope-limited keys that each hold access-ledger:read explicitly. */
    private def limitedHolders: Seq[ResolvedKey] = Seq(
        stored("cat-sales-reader", "pipeline:read:catalog=Sales", "access-ledger:read"),
        stored("own-self-reader", "pipeline:read:owner=self", "tap:read:owner=self", "access-ledger:read"),
        stored("tap-run-self-reader", "tap:run:owner=self", "access-ledger:read"),
        stored("pipelines-only-reader", "tap:read", "pipeline:read:catalog=Sales", "access-ledger:read", "audit:read"),
        stored("wide-sales-reader", "*:*:catalog=Sales", "access-ledger:read")
    )

    // ------------------------------------------------------------ gates

    private case class Gate(cont: Boolean, status: Int, body: String)

    private def response(): (HttpServletResponse, StringWriter, () => Int) = {
        val out = new StringWriter()
        var status = 200
        val resp = mock(classOf[HttpServletResponse])
        when(resp.getWriter).thenReturn(new PrintWriter(out, true))
        doAnswer { i => status = i.getArgument[Int](0); null }.when(resp).setStatus(anyInt())
        (resp, out, () => status)
    }

    /** CapabilityInterceptor.preHandle on GET `path` for `rk`. */
    private def capabilityGate(rk: ResolvedKey, path: String = Base): Gate = {
        val (r, _) = ScopeDenialFixtures.request(rk, "GET", path)
        val (resp, out, status) = response()
        val cont = new CapabilityInterceptor().preHandle(r, resp, null)
        Gate(cont, status(), out.toString)
    }

    private def handlerFor(method: String): HandlerMethod = {
        val m = classOf[AccessLedgerAPIController].getMethods.find(_.getName == method).getOrElse(fail("AccessLedgerAPIController." + method))
        val hm = mock(classOf[HandlerMethod])
        when(hm.getMethodAnnotation(classOf[RequiresRole])).thenReturn(AnnotatedElementUtils.findMergedAnnotation(m, classOf[RequiresRole]))
        when(hm.getBeanType).thenAnswer(_ => classOf[AccessLedgerAPIController])
        hm
    }

    /** RoleEnforcementInterceptor.preHandle on GET `path` (handler `method`)
      * for a session `user`, or a key `rk` with no session. */
    private def roleGate(user: Option[User], rk: ResolvedKey, path: String = Base, method: String = "list"): Gate = {
        val (r, _) = ScopeDenialFixtures.request(rk, "GET", path)
        if (rk != null && user.isEmpty) when(r.getHeader("x-api-key")).thenReturn("sk_invented")
        val (resp, out, status) = response()
        UserContext.clear()
        user.foreach(UserContext.set)
        try {
            val cont = new RoleEnforcementInterceptor().preHandle(r, resp, handlerFor(method))
            Gate(cont, status(), out.toString)
        } finally UserContext.clear()
    }

    private val MethodFor: Map[String, String] = Map(Base -> "list", Base + "/status" -> "status", Base + "/facets" -> "facets", Base + "/export" -> "export")

    private def passesBoth(user: Option[User], rk: ResolvedKey, ctx: String): Unit =
        for (p <- Paths) {
            val c = capabilityGate(rk, p)
            assert(c.cont && c.status == 200 && c.body.isEmpty, s"$ctx: capability gate on GET $p -> ${c.status} ${c.body}")
            val g = roleGate(user, rk, p, MethodFor(p))
            assert(g.cont, s"$ctx: role gate on GET $p -> ${g.status} ${g.body}")
        }

    private def refused(g: Gate): Boolean = !g.cont && g.status == 403

    // ------------------------------------------------------------ controller calls

    private def controller = new AccessLedgerAPIController

    private def list(params: (String, String)*): ResponseEntity[String] =
        LedgerReadFake.invoke(controller, "list", params.toMap).asInstanceOf[ResponseEntity[String]]

    private def ok(res: ResponseEntity[String]): JsonObject = {
        assert(res.getStatusCode.value == 200, res.getStatusCode + " " + res.getBody)
        JsonParser.parseString(res.getBody).getAsJsonObject
    }

    private def entries(res: ResponseEntity[String]): List[JsonObject] =
        ok(res).getAsJsonArray("entries").asScala.toList.map(_.getAsJsonObject)

    private def call(name: String): ResponseEntity[String] = LedgerReadFake.invoke(controller, name, Map.empty).asInstanceOf[ResponseEntity[String]]

    private def export(params: (String, String)*): (Int, String) = {
        val (req, _) = ScopeDenialFixtures.request(stored("exporter", "access-ledger:read"), "GET", Base + "/export")
        val resp = new Resp
        LedgerReadFake.invoke(controller, "export", params.toMap, req, resp.response)
        (resp.status, resp.body)
    }

    private def exportRows(params: (String, String)*): (List[String], List[Map[String, String]]) = {
        val (status, body) = export(params: _*)
        assert(status == 200, status + " " + body.take(500))
        val rows = parseCsv(body)
        assert(rows.nonEmpty, "no header")
        val header = rows.head
        (header, rows.tail.map(v => header.zip(v).toMap))
    }

    // ------------------------------------------------------------ stored records

    private val T0 = Instant.parse("2026-12-10T10:00:00Z")
    private def at(min: Int): Instant = T0.plusSeconds(60L * min)

    private def seed(): Unit = {
        store.add(record(
            at(0),
            keyActor("agent-one"),
            Seq(exact("dataset:objectstore:datris.sales_orders", "sales_orders")),
            pipeline = Some("sales_orders"),
            keyOwner = Some("ann"),
            keyTeam = Some("risk")
        ))
        store.add(record(
            at(1),
            keyActor("agent-two"),
            Seq(notDatris("postgres", "datris.public.hr_salaries")),
            route = "POST /api/v1/query/postgres",
            access = "query:postgres",
            keyOwner = Some("raj"),
            keyTeam = Some("ops")
        ))
        store.add(record(
            at(2),
            assistantActor("ed"),
            Seq(exact("dataset:qdrant:docs", "docs_index")),
            route = "POST /api/v1/search/qdrant",
            access = "search:vector",
            accessType = "search",
            agentSession = Some("chat-7")
        ))
    }

    // ================================================================ routes and vocabulary

    test("the four routes are capability-mapped to access-ledger:read, issuable on a key, and there is no mutation route") {
        Paths.foreach(p => assert(CapabilityRoutes.lookup("GET", p) == RouteCheck.Require("access-ledger", "read"), p))
        assert(CapabilityScopes.Vocabulary.toMap.get("access-ledger").contains(Seq("read")), CapabilityScopes.Vocabulary.map(_._1))
        assert(CapabilityScopes.issueProblem("access-ledger:read").isEmpty, CapabilityScopes.issueProblem("access-ledger:read"))
        assert(CapabilityScopes.issueProblem("access-ledger:write").isDefined)
        Seq("POST", "PUT", "PATCH", "DELETE").foreach(m => assert(CapabilityRoutes.lookup(m, Base) == RouteCheck.Unmapped, m))

        val cls = classOf[AccessLedgerAPIController]
        val prefix = AnnotatedElementUtils.findMergedAnnotation(cls, classOf[RequestMapping])
        assert(prefix != null && (prefix.path().toSeq ++ prefix.value().toSeq).contains(Base))
        val mapped = cls.getDeclaredMethods.toSeq.flatMap(m => Option(AnnotatedElementUtils.findMergedAnnotation(m, classOf[RequestMapping])).map(m -> _))
        assert(mapped.map(_._1.getName).toSet == Set("list", "facets", "status", "export"), mapped.map(_._1.getName))
        mapped.foreach { case (m, a) => assert(a.method().toSeq.map(_.name()) == Seq("GET") && m.getAnnotation(classOf[GetMapping]) != null, m.getName) }
        val roles = Option(cls.getAnnotation(classOf[RequiresRole])).map(_.value().toSeq).getOrElse(Nil)
        assert(roles == Seq("admin"), "@RequiresRole(admin) on the controller, as the audit log: " + roles)
    }

    // ================================================================ Decision 3

    test("an admin session reads it; an editor session gets 403") {
        passesBoth(Some(rheaUser), session(rheaUser), "admin session")
        for (u <- Seq(edUser, vicUser); p <- Paths) {
            val c = capabilityGate(session(u), p)
            assert(refused(c), s"${u.role} session at the capability gate on GET $p -> ${c.status} ${c.body}")
            val g = roleGate(Some(u), session(u), p, MethodFor(p))
            assert(refused(g) && g.body.contains("Insufficient role"), s"${u.role} session at the role gate on GET $p -> ${g.status} ${g.body}")
        }
        seed()
        assert(entries(list()).size == 3)
    }

    test("a full-access key reads it; so does a key holding only access-ledger:read") {
        passesBoth(None, legacyKey, "legacy full-access key")
        passesBoth(None, stored("star-agent", "*:*"), "*:* key")
        passesBoth(None, stored("ledger-reader", "access-ledger:read"), "access-ledger:read key")
        passesBoth(None, stored("ledger-and-audit", "access-ledger:read", "audit:read", "pipeline:read"), "unscoped key holding it")
        seed()
        val o = ok(list())
        assert(o.get("enabled").getAsBoolean && o.getAsJsonArray("entries").size == 3, o.toString)
    }

    test("a scoped key without access-ledger:read gets the does-not-hold 403") {
        for (rk <- Seq(stored("audit-reader", "audit:read"), stored("reader", "pipeline:read", "query:postgres", "metadata:read")); p <- Paths) {
            val c = capabilityGate(rk, p)
            assert(refused(c), s"${rk.label} GET $p -> ${c.status} ${c.body}")
            val o = JsonParser.parseString(c.body).getAsJsonObject
            assert(o.get("required").getAsString == "access-ledger:read", c.body)
            assert(o.get("message").getAsString.contains("does not hold capability 'access-ledger:read'"), c.body)
            assert(!roleGate(None, rk, p, MethodFor(p)).cont, s"${rk.label}: the role gate refuses too")
        }
    }

    test("a catalog-scoped key that holds it gets the install-wide 403") {
        for (rk <- limitedHolders; p <- Paths) {
            assert(CallerVisibility.limited(rk), rk.label + " is a limited caller")
            val c = capabilityGate(rk, p)
            assert(refused(c), s"${rk.label} GET $p -> ${c.status} ${c.body}")
            InstallWideDenial.assertGateBody(c.body, rk.label, "access-ledger:read", "GET " + p)
            assert(CapabilityRoutes.scopeRefusal(rk, "GET", p).contains(CapabilityRoutes.InstallWide), rk.label + " " + p)
        }
        Paths.foreach { p =>
            assert(CapabilityRoutes.refusedForLimited("GET", p), p + " is in InstallWideForLimited")
            assert(!CapabilityRoutes.refusedForRestrictedSession("GET", p), p + " is not a table listing")
        }
    }

    test("a restricted user's session is refused, and so is the ui key acting for one") {
        val bob = session(bobUser)
        assert(bob.restrictedSession)
        val onBehalf = TenantInterceptor.onBehalfOfIdentity(uiKey, bobUser)
        assert(onBehalf.restrictedSession)
        for (p <- Paths) {
            assert(refused(capabilityGate(bob, p)), "restricted session GET " + p)
            assert(refused(roleGate(Some(bobUser), bob, p, MethodFor(p))), "restricted session at the role gate GET " + p)
            assert(refused(capabilityGate(onBehalf, p)), "ui key for a restricted user GET " + p)
            // even were the capability in its bundle, the install-wide refusal holds
            val holding = bob.copy(capabilities = bob.capabilities :+ Capability.parse("access-ledger:read"))
            assert(CapabilityRoutes.scopeRefusal(holding, "GET", p).contains(CapabilityRoutes.InstallWide), p)
        }
        // the ui key acting for an admin, and for an unrestricted editor (role bundle without it)
        val forAdmin = TenantInterceptor.onBehalfOfIdentity(uiKey, rheaUser)
        assert(capabilityGate(forAdmin).cont, "ui key for an admin")
        assert(refused(capabilityGate(TenantInterceptor.onBehalfOfIdentity(uiKey, edUser))), "ui key for an editor")
    }

    test("no key template, role bundle or the recovery agent's key gains access-ledger:read") {
        for (n <- KeyTemplatesForSpecs.names)
            assert(!KeyTemplatesForSpecs.capabilities(n).exists(_.startsWith("access-ledger")), n + ": " + KeyTemplatesForSpecs.capabilities(n))
        assert(!RecoveryKey.Capabilities.exists(_.startsWith("access-ledger")), RecoveryKey.Capabilities)
        for (role <- Seq(User.RoleEditor, User.RoleViewer))
            assert(!APIKeyValidator.resolveFromSession(User("x", "h", role, null, null, null)).matchesResourceAction("access-ledger", "read"), role)
        val recovery = stored(RecoveryKey.Label, RecoveryKey.Capabilities: _*)
        assert(!MCPToolRoutes.allowedTools(recovery).contains("list_data_access"))
    }

    // ================================================================ ledger off

    test("ledger off answers enabled false and no entries") {
        seed()
        for (env <- Seq(envOn(ledger = false), envOn())) {
            GlobalStateFixture.installEnv(env)
            AccessLedger.active = false // the flag off; or on, but start() did not succeed
            val o = ok(list())
            assert(!o.get("enabled").getAsBoolean, o.toString)
            assert(o.getAsJsonArray("entries").size == 0, o.toString)
            val s = ok(call("status"))
            assert(!s.get("enabled").getAsBoolean, s.toString)
            val f = ok(call("facets"))
            assert(f.has("enabled") && !f.get("enabled").getAsBoolean, f.toString)
        }
        assert(store.finds == 0, "the ledger is not read while it is off: " + store.calls)
    }

    test("ledger on: status says enabled; facets list the actors seen") {
        seed()
        assert(ok(call("status")).get("enabled").getAsBoolean)
        val f = ok(call("facets"))
        val actors = Option(f.getAsJsonArray("actors")).map(_.asScala.map(_.getAsString).toSet).getOrElse(Set.empty)
        assert(Set("agent-one", "agent-two", "session:ed").subsetOf(actors), f.toString)
    }

    test("the list answers entries newest first in the public shape, and a next cursor") {
        seed()
        val o = ok(list("limit" -> "2"))
        assert(o.get("enabled").getAsBoolean)
        val got = o.getAsJsonArray("entries").asScala.toList.map(_.getAsJsonObject)
        assert(got.map(_.getAsJsonObject("actor").get("label").getAsString) == List("session:ed", "agent-two"))
        assert(got.forall(e => e.has("id") && !e.has("_id") && !e.has("tsDate")), got.toString)
        assert(o.has("nextCursor"), o.toString)
        val next = entries(list("limit" -> "2", "cursor" -> o.get("nextCursor").getAsString))
        assert(next.map(_.getAsJsonObject("actor").get("label").getAsString) == List("agent-one"))
    }

    test("the list takes every filter of Decision 2 as a request parameter") {
        val names = LedgerReadFake.paramNames(controller, "list").toSet
        val want = Set(
            "since",
            "until",
            "actor",
            "actorType",
            "keyOwner",
            "keyTeam",
            "dataset",
            "pipeline",
            "resolution",
            "flagged",
            "accessType",
            "outcome",
            "limit",
            "cursor"
        )
        assert(want.subsetOf(names), "missing " + (want -- names))
        val exp = LedgerReadFake.paramNames(controller, "export").toSet
        assert((want -- Set("limit", "cursor")).subsetOf(exp), "export missing " + ((want -- Set("limit", "cursor")) -- exp))
        seed()
        assert(entries(list("keyTeam" -> "ops")).map(_.getAsJsonObject("actor").get("label").getAsString) == List("agent-two"))
        assert(entries(list("flagged" -> "true")).map(_.get("resolution").getAsString) == List("not-datris"))
        assert(entries(list("dataset" -> "QDRANT")).size == 1)
    }

    // ================================================================ adversarial request input

    /** 400, or what `bodyOk` accepts of a 200; never a 5xx or an exception other than Spring's own 400 for an unbindable value. */
    private def badOr200(params: (String, String)*)(bodyOk: List[JsonObject] => Boolean): Unit = {
        val res =
            try list(params: _*)
            catch { case _: LedgerReadFake.BindFailure => return } // Spring answers 400 before the handler
        val code = res.getStatusCode.value
        assert(code == 400 || code == 200, params + " -> " + code + " " + res.getBody)
        if (code == 200) assert(bodyOk(entries(res)), params + " -> " + res.getBody)
    }

    test("limit above the maximum, zero, negative or not a number never fails the server") {
        (0 until 1100).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("bulk"), Seq(exact("dataset:objectstore:datris.bulk")))))
        assert(entries(list("limit" -> "5000")).size == 1000)
        badOr200("limit" -> "0")(e => e.size <= 100)
        badOr200("limit" -> "-3")(e => e.size <= 100)
        badOr200("limit" -> "99999999999")(e => e.size <= 1000)
        badOr200("limit" -> "abc")(_ => false)
    }

    test("a malformed or foreign cursor never fails the server") {
        seed()
        for (c <- Seq("garbage", "{\"$gt\":\"\"}", "0" * 24, "ffffffffffffffffffffffff", "\u0000"))
            badOr200("cursor" -> c)(e => e.size <= 3)
    }

    test("since and until: not a time is 400; since after until matches nothing") {
        seed()
        assert(list("since" -> "yesterday").getStatusCode.value == 400)
        assert(list("until" -> "{\"$gt\":0}").getStatusCode.value == 400)
        badOr200("since" -> at(2).toString, "until" -> at(0).toString)(_.isEmpty)
    }

    test("an unknown resolution, accessType or flagged value is refused or matches nothing") {
        seed()
        badOr200("resolution" -> "everything")(_.isEmpty)
        badOr200("resolution" -> "{\"$ne\":\"exact\"}")(_.isEmpty)
        badOr200("accessType" -> "drop")(_.isEmpty)
        badOr200("flagged" -> "maybe")(_.isEmpty)
    }

    test("filter values holding Mongo operators or patterns match nothing over REST") {
        seed()
        for (k <- Seq("actor", "actorType", "keyOwner", "keyTeam", "dataset", "pipeline", "outcome"); v <- Seq("{\"$ne\":null}", ".*", "$where", "[a-z]+"))
            badOr200(k -> v)(_.isEmpty)
    }

    // ================================================================ Decision 6: the CSV

    private val CsvColumns: List[String] = List(
        "ts",
        "actorType",
        "actor",
        "keyOwner",
        "keyTeam",
        "onBehalfOf",
        "agentSession",
        "reason",
        "route",
        "access",
        "accessType",
        "pipeline",
        "datasetId",
        "table",
        "resolution",
        "flagged",
        "rowCount",
        "outcome"
    )

    test("the export has one row per dataset and is capped") {
        store.add(record(at(0), keyActor("agent-none"), Nil, unresolvedReason = Some("parse-failed"), outcome = "failure"))
        store.add(
            record(
                at(1),
                keyActor("agent-three"),
                Seq(exact("dataset:objectstore:datris.a", "a"), exact("dataset:objectstore:datris.b", "b"), notDatris("postgres", "datris.public.x")),
                keyOwner = Some("ann"),
                keyTeam = Some("risk"),
                rowCount = Some(42L)
            )
        )
        store.add(record(
            at(2),
            assistantActor("ed"),
            Seq(exact("dataset:qdrant:docs", "docs_index")),
            accessType = "search",
            agentSession = Some("chat-7"),
            reason = Some("why")
        ))
        val (header, rows) = exportRows()
        assert(header == CsvColumns, header.mkString(","))
        assert(rows.forall(_.size == CsvColumns.size), rows.toString)
        // newest first; the three-dataset record is three rows; the record with none is one row
        assert(rows.map(_("actor")) == List("session:ed", "agent-three", "agent-three", "agent-three", "agent-none"), rows.map(_("actor")))
        val three = rows.filter(_("actor") == "agent-three")
        assert(three.map(_("datasetId")) == List("dataset:objectstore:datris.a", "dataset:objectstore:datris.b", ""), three.toString)
        assert(three.map(_("table")) == List("", "", "datris.public.x"), three.toString)
        assert(three.map(_("resolution")).toSet == Set("not-datris"), "the record's resolution on each of its rows: " + three)
        assert(three.forall(r => r("keyOwner") == "ann" && r("keyTeam") == "risk" && r("rowCount") == "42" && r("flagged") == "true"), three.toString)
        val none = rows.find(_("actor") == "agent-none").get
        assert(none("datasetId") == "" && none("resolution") == "unresolved" && none("outcome") == "failure", none.toString)
        val chat = rows.head
        assert(chat("actorType") == "assistant" && chat("onBehalfOf") == "ed" && chat("agentSession") == "chat-7" && chat("reason") == "why", chat.toString)
        assert(chat("ts") == at(2).toString && chat("route") == "POST /api/v1/query/objectstore" && chat("accessType") == "search", chat.toString)
    }

    test("the export is capped at 50,000 rows, newest first") {
        (0 to 50000).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("bulk-" + (i % 7)), Seq(exact("dataset:objectstore:datris.bulk")))))
        val (_, all) = exportRows()
        // Story 4 review round 1, finding 2 (lead): a capped export ends with a `# truncated` marker line,
        // so the file never looks complete; exactly 50,000 data rows before it.
        assert(all.last.values.headOption.exists(_.startsWith("# truncated")), all.last)
        val rows = all.init
        assert(rows.size == 50000, rows.size)
        assert(rows.head("ts") == T0.plusSeconds(50000L).toString, rows.head)
        assert(!rows.exists(_("ts") == T0.toString), "the oldest record is the one left out")
    }

    test("the cap counts rows, not records: records of three datasets never exceed 50,000 rows") {
        val ds = Seq(exact("dataset:objectstore:datris.a"), exact("dataset:objectstore:datris.b"), exact("dataset:objectstore:datris.c"))
        (0 until 16667).foreach(i => store.add(record(T0.plusSeconds(i.toLong), keyActor("tri"), ds)))
        val (_, rows) = exportRows()
        assert(rows.size <= 50000 && rows.size >= 49998, rows.size)
    }

    test("the export escapes commas, quotes and line breaks per RFC 4180") {
        val reason = "he said \"stop\", then\nleft,\r\nagain"
        store.add(record(at(0), keyActor("agent-one"), Seq(exact("dataset:objectstore:datris.a")), reason = Some(reason)))
        val (status, body) = export()
        assert(status == 200)
        assert(body.contains("\"he said \"\"stop\"\", then\nleft,\r\nagain\""), body)
        val rows = parseCsv(body)
        assert(rows.size == 2, rows.toString)
        assert(rows.head.zip(rows(1)).toMap.apply("reason") == reason)
    }

    test("the export neutralises spreadsheet formulas in every text column") {
        val hostile = Map(
            "actor" -> "=HYPERLINK(\"http://x\")",
            "keyOwner" -> "+1+1",
            "keyTeam" -> "-2+3",
            "agentSession" -> "@SUM(A1)",
            "reason" -> "\tcmd",
            "pipeline" -> "=pipe",
            "datasetId" -> "-dataset:objectstore:x",
            "table" -> "@datris.public.t",
            "route" -> "\rPOST /api/v1/query/postgres"
        )
        store.add(
            record(
                at(0),
                keyActor(hostile("actor")),
                Seq(exact(hostile("datasetId")), notDatris("postgres", hostile("table"))),
                pipeline = Some(hostile("pipeline")),
                keyOwner = Some(hostile("keyOwner")),
                keyTeam = Some(hostile("keyTeam")),
                agentSession = Some(hostile("agentSession")),
                reason = Some(hostile("reason")),
                route = hostile("route")
            )
        )
        store.add(record(at(1), assistantActor("=evil"), Nil, reason = Some("a=b, -ok inside")))
        val (_, rows) = exportRows()
        val chat = rows.head
        assert(chat("onBehalfOf") == "'=evil", chat.toString)
        assert(chat("actor") == "session:=evil", "a label not starting with a formula character is unchanged: " + chat)
        assert(chat("reason") == "a=b, -ok inside", "only the first character counts: " + chat)
        val key = rows.filter(_("actorType") == "api-key")
        assert(key.size == 2, rows.toString)
        for ((col, v) <- hostile; r <- key if r(col).nonEmpty)
            assert(r(col) == "'" + v, s"$col: ${r(col)}")
        assert(key.exists(_("datasetId") == "'" + hostile("datasetId")) && key.exists(_("table") == "'" + hostile("table")), key.toString)
    }

    test("the export takes the filters") {
        seed()
        val (_, rows) = exportRows("keyTeam" -> "ops")
        assert(rows.map(_("actor")) == List("agent-two"), rows.toString)
        val (_, flagged) = exportRows("flagged" -> "true")
        assert(flagged.map(_("resolution")) == List("not-datris"), flagged.toString)
    }

    // ================================================================ Decision 9 and side effects

    test("reading the ledger writes no ledger record and no audit row; the export writes one audit row") {
        seed()
        list()
        list("flagged" -> "true")
        call("facets")
        call("status")
        assert(audit.isEmpty, "a page read is not audited: " + audit.map(e => e.category + "/" + e.action))
        assert(ledgerWritten.isEmpty, "reading the ledger is not a ledger record: " + ledgerWritten)
        exportRows("keyTeam" -> "ops")
        assert(audit.map(e => e.category + "/" + e.action) == List("access-ledger/export"), audit.toString)
        assert(ledgerWritten.isEmpty, ledgerWritten.toString)
        // not a recorded read, and not audited as a read unless reads are audited
        Paths.foreach { p =>
            assert(!AccessLedgerRoutes.isRecorded("GET", p), p)
            assert(AuditClassifier.classify("GET", p, logReads = false).isEmpty, p + " -> " + AuditClassifier.classify("GET", p, logReads = false))
        }
    }

    test("access-ledger:read is not gateable by the agent policy") {
        assert(CapabilityRoutes.allActionKeys.contains("access-ledger:read"), "the route table grants it")
        assert(!PolicyRoutes.isGateable("access-ledger:read"))
        assert(!PolicyRoutes.catalog.contains("access-ledger:read"))
    }
}
